// ClipSync GNOME Shell extension (works with the original, unmodified server.py).
// It starts server.py, pushes clipboard changes to it, and reads its output for status.
// Pairing: server.py --pair (the [y/N] question is answered from a dialog via stdin).
// Devices: server.py --list / --revoke.

import Clutter from 'gi://Clutter';
import Gio from 'gi://Gio';
import GLib from 'gi://GLib';
import Meta from 'gi://Meta';
import Pango from 'gi://Pango';
import St from 'gi://St';

import {Extension} from 'resource:///org/gnome/shell/extensions/extension.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import * as MessageTray from 'resource:///org/gnome/shell/ui/messageTray.js';
import * as ModalDialog from 'resource:///org/gnome/shell/ui/modalDialog.js';
import * as PanelMenu from 'resource:///org/gnome/shell/ui/panelMenu.js';
import * as PopupMenu from 'resource:///org/gnome/shell/ui/popupMenu.js';

const MAX_CLIPBOARD_CHARS = 200000;
const MAX_LOG_LINES = 80;
const PAIR_WINDOW_S = 120;

// ---- small promise wrappers (no Gio._promisify, so nothing depends on shell internals)
function connectSocket(client, address, cancellable) {
    return new Promise((resolve, reject) => {
        client.connect_async(address, cancellable, (c, res) => {
            try {
                resolve(c.connect_finish(res));
            } catch (e) {
                reject(e);
            }
        });
    });
}

function writeBytes(stream, bytes, cancellable) {
    return new Promise((resolve, reject) => {
        stream.write_bytes_async(new GLib.Bytes(bytes), GLib.PRIORITY_DEFAULT, cancellable, (s, res) => {
            try {
                resolve(s.write_bytes_finish(res));
            } catch (e) {
                reject(e);
            }
        });
    });
}

function readLine(stream, cancellable) {
    return new Promise((resolve, reject) => {
        stream.read_line_async(GLib.PRIORITY_DEFAULT, cancellable, (s, res) => {
            try {
                const [line] = s.read_line_finish_utf8(res);
                resolve(line);
            } catch (e) {
                reject(e);
            }
        });
    });
}

function waitProc(proc, cancellable) {
    return new Promise((resolve, reject) => {
        proc.wait_async(cancellable, (p, res) => {
            try {
                p.wait_finish(res);
                resolve();
            } catch (e) {
                reject(e);
            }
        });
    });
}

function runCapture(argv, cancellable) {
    return new Promise((resolve, reject) => {
        const proc = Gio.Subprocess.new(argv, Gio.SubprocessFlags.STDOUT_PIPE | Gio.SubprocessFlags.STDERR_MERGE);
        proc.communicate_utf8_async(null, cancellable, (p, res) => {
            try {
                const [, out] = p.communicate_utf8_finish(res);
                resolve(out ?? '');
            } catch (e) {
                reject(e);
            }
        });
    });
}

const hhmmss = () => GLib.DateTime.new_now_local().format('%H:%M:%S');

function formatBytes(n) {
    if (n < 1024)
        return `${n} B`;
    if (n < 1024 * 1024)
        return `${(n / 1024).toFixed(1)} KB`;
    if (n < 1024 * 1024 * 1024)
        return `${(n / (1024 * 1024)).toFixed(1)} MB`;
    return `${(n / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

function isCancelled(e) {
    return e instanceof GLib.Error && e.matches(Gio.io_error_quark(), Gio.IOErrorEnum.CANCELLED);
}

function getUid() {
    try {
        return new Gio.Credentials().get_unix_user();
    } catch (e) {
        return 0;
    }
}

export default class ClipSyncExtension extends Extension {
    enable() {
        this._destroyed = false;
        this._cancellable = new Gio.Cancellable();
        this._timers = new Set();
        this._sleepResolvers = new Set();
        this._dbusSubs = new Set();

        const runtime = GLib.getenv('XDG_RUNTIME_DIR') || `/tmp/clipsync-${getUid()}`;
        this._sockPath = GLib.build_filenamev([runtime, 'clipsync.sock']);
        this._serverPath = this.dir.get_child('server.py').get_path();

        this._logs = [];
        this._proc = null;
        this._stopping = false;
        this._state = 'starting';       // starting | running | stopped | failed | external
        this._error = null;
        this._lastStderr = '';
        this._fingerprint = null;
        this._mdns = null;              // null = unknown, true = announced via Avahi, false = off
        this._connected = new Set();    // 8-char device id prefixes with a live session
        this._devices = [];             // from server.py --list
        this._devicesKey = null;
        this._pair = {open: false, name: null, code: null};
        this._pairTimer = 0;
        this._syncEnabled = true;
        this._lastSent = '';
        this._clipTimer = 0;
        this._pairDialog = null;
        this._pairSource = null;
        this._deviceDialog = null;
        this._logsDialog = null;
        this._logsLabel = null;
        this._logsScroll = null;

        this._buildIndicator();
        this._selection = global.display.get_selection();
        this._ownerId = this._selection.connect('owner-changed', (_s, type) => {
            if (type !== Meta.SelectionType.SELECTION_CLIPBOARD)
                return;
            this._clipTimer = this._clear(this._clipTimer);
            this._clipTimer = this._timeout(150, () => {
                this._clipTimer = 0;
                this._forwardClipboard();
            });
        });
        this._update();
        this._start([]);
    }

    disable() {
        this._destroyed = true;
        if (this._selection && this._ownerId)
            this._selection.disconnect(this._ownerId);
        this._ownerId = 0;
        this._selection = null;
        for (const id of this._timers)
            GLib.source_remove(id);
        this._timers.clear();
        for (const entry of this._sleepResolvers)
            entry.resolve();
        this._sleepResolvers.clear();
        for (const subId of this._dbusSubs) {
            try {
                Gio.DBus.session.signal_unsubscribe(subId);
            } catch (e) {
                // ignore
            }
        }
        this._dbusSubs.clear();
        this._cancellable?.cancel();
        this._closeDialog('_pairDialog');
        this._closeDialog('_deviceDialog');
        this._closeDialog('_logsDialog');
        this._dropPairNote();
        if (this._proc) {
            this._stopping = true;
            this._terminateProc(this._proc);
            this._proc = null;
        }
        this._lastSent = '';
        this._lastStderr = '';
        this._logs = [];
        this._indicator?.destroy();
        this._indicator = null;
        this._cancellable = null;
    }

    // ------------------------------------------------------------ helpers
    _timeout(ms, fn) {
        const id = GLib.timeout_add(GLib.PRIORITY_DEFAULT, ms, () => {
            this._timers.delete(id);
            if (!this._destroyed)
                fn();
            return GLib.SOURCE_REMOVE;
        });
        this._timers.add(id);
        return id;
    }

    _clear(id) {
        if (id && this._timers.delete(id))
            GLib.source_remove(id);
        return 0;
    }

    _sleep(ms) {
        return new Promise(resolve => {
            if (this._destroyed) {
                resolve();
                return;
            }
            const entry = {resolve, id: 0};
            entry.id = GLib.timeout_add(GLib.PRIORITY_DEFAULT, ms, () => {
                this._timers.delete(entry.id);
                this._sleepResolvers.delete(entry);
                resolve();
                return GLib.SOURCE_REMOVE;
            });
            this._timers.add(entry.id);
            this._sleepResolvers.add(entry);
        });
    }

    _terminateProc(proc) {
        // Close stdin first so server.py exits promptly even if waiting at input().
        try {
            proc.get_stdin_pipe()?.close_async(GLib.PRIORITY_DEFAULT, null, null);
        } catch (e) {
            // ignore
        }
        try {
            proc.send_signal(15);
        } catch (e) {
            // already gone
        }
    }

    _notify(text) {
        Main.notify('ClipSync', text);
    }

    _log(line) {
        if (!this._logs)
            return;
        this._logs.push(`${hhmmss()}  ${line}`);
        while (this._logs.length > MAX_LOG_LINES)
            this._logs.shift();
        if (this._logsLabel) {
            this._logsLabel.text = this._logs.join('\n');
            this._timeout(30, () => {
                const adj = this._logsScroll?.vadjustment;
                if (adj)
                    adj.value = adj.upper - adj.page_size;
            });
        }
    }

    _setError(msg) {
        this._error = `[${hhmmss()}] ${msg}`;
        this._log(`ERR ${msg}`);
        this._update();
    }

    _copy(text) {
        this._lastSent = text;
        St.Clipboard.get_default().set_text(St.ClipboardType.CLIPBOARD, text);
    }

    _closeDialog(field) {
        const d = this[field];
        this[field] = null;
        if (field === '_logsDialog') {
            this._logsLabel = null;
            this._logsScroll = null;
        }
        try {
            d?.close();
        } catch (e) {
            // already closed
        }
    }

    // ------------------------------------------------------------ talking to server.py (control socket)
    async _request(obj) {
        if (this._destroyed)
            throw new Error('extension disabled');
        const parent = this._cancellable;
        const cancellable = new Gio.Cancellable();
        const parentId = parent ? parent.connect(() => cancellable.cancel()) : 0;
        let timedOut = false;
        const timer = this._timeout(4000, () => {
            timedOut = true;
            cancellable.cancel();
        });
        let conn = null;
        try {
            conn = await connectSocket(new Gio.SocketClient(), Gio.UnixSocketAddress.new(this._sockPath), cancellable);
            const data = new TextEncoder().encode(`${JSON.stringify(obj)}\n`);
            let off = 0;
            while (off < data.length)
                off += await writeBytes(conn.get_output_stream(), data.subarray(off), cancellable);
            const din = new Gio.DataInputStream({base_stream: conn.get_input_stream(), close_base_stream: false});
            const line = await readLine(din, cancellable);
            if (line === null)
                throw new Error('server closed the connection');
            return JSON.parse(line);
        } catch (e) {
            if (timedOut)
                throw new Error('server did not answer in time');
            throw e;
        } finally {
            this._clear(timer);
            if (parentId && parent)
                parent.disconnect(parentId);
            try {
                conn?.close(null);
            } catch (e) {
                // ignore
            }
        }
    }

    async _socketAlive() {
        try {
            const conn = await connectSocket(new Gio.SocketClient(), Gio.UnixSocketAddress.new(this._sockPath), this._cancellable);
            conn.close(null);
            return true;
        } catch (e) {
            return false;
        }
    }

    // ------------------------------------------------------------ running server.py
    async _start(extraArgs) {
        if (this._destroyed || this._proc)
            return;
        this._state = 'starting';
        this._update();

        if (!GLib.file_test(this._serverPath, GLib.FileTest.EXISTS)) {
            this._state = 'failed';
            this._setError('server.py is missing from the extension folder');
            return;
        }

        if (GLib.file_test(this._sockPath, GLib.FileTest.EXISTS)) {
            if (await this._socketAlive()) {
                if (this._destroyed)
                    return;
                // Someone else already runs the server: use it, do not start a second one.
                this._state = 'external';
                this._log('using a server that is already running');
                this._loadDevices();
                this._update();
                return;
            }
            if (this._destroyed || this._proc)
                return;
            // Avoid sync file deletion on the Shell main thread; server.py unlinks stale sockets itself.
            this._log('stale control socket found; server.py will replace it');
        }

        try {
            const proc = Gio.Subprocess.new(
                ['python3', '-u', this._serverPath, ...extraArgs],
                Gio.SubprocessFlags.STDIN_PIPE | Gio.SubprocessFlags.STDOUT_PIPE | Gio.SubprocessFlags.STDERR_PIPE);
            this._proc = proc;
            this._stopping = false;
            this._lastStderr = '';
            this._connected.clear();
            this._mdns = null;
            this._log(`starting server.py ${extraArgs.join(' ')}`.trim());
            this._readPipe(proc.get_stdout_pipe(), false);
            this._readPipe(proc.get_stderr_pipe(), true);
            this._watch(proc);
            this._state = 'running';
            this._error = null;
            this._loadDevices();
        } catch (e) {
            this._state = 'failed';
            this._setError(`Could not start server.py: ${e.message}`);
        }
        this._update();
    }

    async _readPipe(stream, isErr) {
        const din = new Gio.DataInputStream({base_stream: stream, close_base_stream: true});
        try {
            while (!this._destroyed) {
                const line = await readLine(din, this._cancellable);
                if (line === null)
                    break;
                if (String(line).trim() === '')
                    continue;
                if (isErr)
                    this._lastStderr = String(line);
                this._log(isErr ? `stderr: ${line}` : String(line));
                if (!isErr)
                    this._parseLine(String(line));
            }
        } catch (e) {
            if (!isCancelled(e) && !this._destroyed)
                this._log(`ERR could not read server output: ${e.message}`);
        }
    }

    async _watch(proc) {
        try {
            await waitProc(proc, this._cancellable);
        } catch (e) {
            return;
        }
        if (this._destroyed)
            return;
        if (this._proc === proc)
            this._proc = null;
        this._connected.clear();
        this._mdns = null;
        this._pair = {open: false, name: null, code: null};
        this._closeDialog('_pairDialog');
        if (this._stopping) {
            this._state = 'stopped';
        } else {
            this._state = 'failed';
            const code = proc.get_if_exited() ? proc.get_exit_status() : -proc.get_term_sig();
            this._setError(`Server exited (code ${code})${this._lastStderr ? `: ${this._lastStderr}` : ''}`);
        }
        this._update();
    }

    async _stop() {
        const proc = this._proc;
        if (!proc) {
            if (this._state === 'external')
                this._notify('The server was started outside the extension. Stop it yourself.');
            return;
        }
        this._stopping = true;
        this._terminateProc(proc);
    }

    async _restart(extraArgs = []) {
        if (this._state === 'external') {
            this._notify('The server was started outside the extension. Restart it yourself.');
            return;
        }
        if (this._proc) {
            const proc = this._proc;
            this._stopping = true;
            this._terminateProc(proc);
            for (let i = 0; i < 30 && this._proc === proc && !this._destroyed; i++)
                await this._sleep(100);
        }
        if (this._destroyed)
            return;
        await this._sleep(450);
        if (this._destroyed)
            return;
        this._error = null;
        await this._start(extraArgs);
    }

    // ------------------------------------------------------------ reading server.py output
    _parseLine(line) {
        let m;
        if ((m = line.match(/^session registered for (\w+)/))) {
            this._connected.add(m[1]);
            this._update();
        } else if ((m = line.match(/^session removed for (\w+)/))) {
            this._connected.delete(m[1]);
            this._update();
        } else if ((m = line.match(/^fingerprint:\s*(\S+)/))) {
            this._fingerprint = m[1];
        } else if ((m = line.match(/^pairing is OPEN for (\d+) seconds/))) {
            this._pair = {open: true, name: null, code: null};
            this._pairTimer = this._clear(this._pairTimer);
            this._pairTimer = this._timeout(Number(m[1]) * 1000, () => {
                this._pairTimer = 0;
                if (!this._pair.code)
                    this._pair = {open: false, name: null, code: null};
                this._update();
            });
            this._update();
        } else if ((m = line.match(/^=== Pair request from '(.*)' \(id (\w+)\) ===/))) {
            this._pair.name = m[1];
        } else if ((m = line.match(/^=== Code: (\d{3} \d{3}) ===/))) {
            this._pair.code = m[1];
            this._pairNotify(`${this._pair.name ?? 'Phone'}: ${m[1]}`);
            this._openPairDialog();
            this._update();
        } else if ((m = line.match(/paired with '(.*)'\s*$/))) {
            this._endPairing(`Paired with ${m[1]}`);
            this._loadDevices();
        } else if (line.includes('pairing denied') || line.includes('pairing timed out')) {
            this._endPairing(line.slice(line.indexOf('pairing')));
        } else if ((m = line.match(/^file received from \w+:\s+(.+)\s+\((\d+) bytes\)\s*$/))) {
            this._notify(`Received ${m[1]} (${formatBytes(Number(m[2]))}) → ~/Downloads/ClipSync`);
        } else if ((m = line.match(/^file sent to \w+:\s+(.+)\s+\((\d+) bytes\)\s*$/))) {
            this._notify(`Sent ${m[1]} (${formatBytes(Number(m[2]))}) to phone`);
        } else if (line.startsWith('announcing')) {
            this._mdns = true;
            this._update();
        } else if (line.startsWith('discovery is OFF')) {
            this._mdns = false;
            this._setError(`${line}. The phone cannot find this laptop automatically.`);
        } else if (line.startsWith('bad message')) {
            this._setError(line);
        }
    }

    _pairNotify(body) {
        this._dropPairNote();
        try {
            const source = new MessageTray.Source({title: 'ClipSync', iconName: 'phone-symbolic'});
            Main.messageTray.add(source);
            const note = new MessageTray.Notification({
                source, title: 'ClipSync — Pairing Code', body, isTransient: true,
            });
            source.addNotification(note);
            this._pairSource = source;
        } catch (e) {
            Main.notify('ClipSync — Pairing Code', body);
        }
    }

    _dropPairNote() {
        const source = this._pairSource;
        this._pairSource = null;
        try {
            source?.destroy();
        } catch (e) {
            // already gone
        }
    }

    _endPairing(message) {
        this._pair = {open: false, name: null, code: null};
        this._pairTimer = this._clear(this._pairTimer);
        this._closeDialog('_pairDialog');
        this._dropPairNote();
        this._notify(message);
        this._update();
    }

    // ------------------------------------------------------------ devices (server.py --list / --revoke)
    async _loadDevices() {
        try {
            const out = await runCapture(['python3', this._serverPath, '--list'], this._cancellable);
            const devices = [];
            for (const line of out.split('\n')) {
                const m = line.match(/^(\S+)\s{2}(.*)\s{2}paired (\S+)\s{2}last seen (\S+)\s*$/);
                if (m)
                    devices.push({id: m[1], name: m[2], paired_at: m[3], last_seen: m[4]});
            }
            this._devices = devices;
            this._update();
        } catch (e) {
            if (!isCancelled(e))
                this._log(`ERR could not read the device list: ${e.message}`);
        }
    }

    async _revoke(device) {
        try {
            const out = await runCapture(['python3', this._serverPath, '--revoke', device.id], this._cancellable);
            this._notify(out.trim() || `Revoked ${device.name}`);
            this._log(`revoked ${device.name}`);
        } catch (e) {
            if (!isCancelled(e))
                this._setError(`Revoke failed: ${e.message}`);
        }
        this._loadDevices();
    }

    _isConnected(device) {
        for (const prefix of this._connected) {
            if (device.id.startsWith(prefix))
                return true;
        }
        return false;
    }

    // ------------------------------------------------------------ clipboard
    _readClipboard() {
        return new Promise(resolve => {
            St.Clipboard.get_default().get_text(St.ClipboardType.CLIPBOARD, (_c, text) => resolve(text));
        });
    }

    async _forwardClipboard() {
        if (!this._syncEnabled || !['running', 'external'].includes(this._state))
            return;
        const text = await this._readClipboard();
        if (this._destroyed || !text || text.length > MAX_CLIPBOARD_CHARS || text === this._lastSent)
            return;
        this._lastSent = text;
        try {
            await this._request({type: 'changed', text});
        } catch (e) {
            if (!isCancelled(e))
                this._log(`ERR could not forward clipboard: ${e.message}`);
        }
    }

    async _sendNow() {
        const text = await this._readClipboard();
        if (!text) {
            this._notify('The clipboard is empty or not text.');
            return;
        }
        if (text.length > MAX_CLIPBOARD_CHARS) {
            this._notify(`Clipboard text is too long (max ${MAX_CLIPBOARD_CHARS} characters).`);
            return;
        }
        try {
            const resp = await this._request({type: 'changed', text, force: true});
            this._lastSent = text;
            if (!resp.ok)
                this._notify(`Could not send: ${resp.reason ?? 'unknown error'}`);
            else if (resp.sent === 0)
                this._notify('No phone is connected right now.');
            else
                this._notify(`Sent ${text.length} characters to ${resp.sent} device(s).`);
        } catch (e) {
            this._setError(`Send clipboard failed: ${e.message}`);
        }
    }

    // ------------------------------------------------------------ file transfer (via XDG Desktop Portal)
    _pickAndSendFiles() {
        if (this._destroyed || !['running', 'external'].includes(this._state))
            return;
        this._indicator?.menu.close();

        const bus = Gio.DBus.session;
        const uniqueName = bus.get_unique_name();
        if (!uniqueName) {
            this._setError('Could not open file chooser (no D-Bus session).');
            return;
        }
        const token = `clipsync_${GLib.uuid_string_random().replace(/-/g, '_')}`;
        const sender = uniqueName.slice(1).replace(/\./g, '_');
        const expectedPath = `/org/freedesktop/portal/desktop/request/${sender}/${token}`;

        let subId = 0;
        const cleanup = () => {
            if (subId) {
                this._dbusSubs.delete(subId);
                try {
                    bus.signal_unsubscribe(subId);
                } catch (e) {
                    // ignore
                }
                subId = 0;
            }
        };

        subId = bus.signal_subscribe(
            'org.freedesktop.portal.Desktop',
            'org.freedesktop.portal.Request',
            'Response',
            expectedPath,
            null,
            Gio.DBusSignalFlags.NONE,
            (_conn, _sender, _path, _iface, _signal, params) => {
                cleanup();
                if (this._destroyed)
                    return;
                try {
                    const [response, results] = params.deepUnpack();
                    if (response !== 0)
                        return;
                    const uris = results.uris?.deepUnpack() ?? [];
                    const paths = uris
                        .map(u => Gio.File.new_for_uri(u).get_path())
                        .filter(p => !!p);
                    if (paths.length > 0)
                        this._offerFiles(paths);
                } catch (e) {
                    this._setError(`File chooser failed: ${e.message}`);
                }
            }
        );
        this._dbusSubs.add(subId);

        const options = {
            handle_token: new GLib.Variant('s', token),
            multiple: new GLib.Variant('b', true),
        };
        bus.call(
            'org.freedesktop.portal.Desktop',
            '/org/freedesktop/portal/desktop',
            'org.freedesktop.portal.FileChooser',
            'OpenFile',
            new GLib.Variant('(ssa{sv})', ['', 'Send file to phone', options]),
            null,
            Gio.DBusCallFlags.NONE,
            -1,
            this._cancellable,
            (conn, res) => {
                try {
                    conn.call_finish(res);
                } catch (e) {
                    cleanup();
                    if (!isCancelled(e) && !this._destroyed)
                        this._setError(`Could not open file chooser: ${e.message}`);
                }
            }
        );
    }

    async _offerFiles(paths) {
        let offered = 0;
        let lastName = '';
        for (const path of paths) {
            if (this._destroyed)
                return;
            try {
                const resp = await this._request({type: 'send_file', path});
                if (!resp.ok) {
                    this._notify(`Could not send file: ${resp.reason ?? 'unknown error'}`);
                    return;
                }
                if (resp.sent === 0) {
                    this._notify('No phone is connected right now.');
                    return;
                }
                offered++;
                lastName = resp.name ?? GLib.path_get_basename(path);
            } catch (e) {
                if (!isCancelled(e) && !this._destroyed)
                    this._setError(`Send file failed: ${e.message}`);
                return;
            }
        }
        if (offered === 1)
            this._notify(`Sending ${lastName} to phone…`);
        else if (offered > 1)
            this._notify(`Sending ${offered} files to phone…`);
    }

    // ------------------------------------------------------------ pairing
    async _startPairing() {
        if (this._state === 'external') {
            this._notify('The server was started outside the extension. Run it with --pair yourself.');
            return;
        }
        this._notify(`Restarting the server to announce this laptop on the network. Pairing stays open for ${PAIR_WINDOW_S} seconds: start pairing in the phone app.`);
        await this._restart(['--pair']);
    }

    async _answerPairing(yes) {
        const pipe = this._proc?.get_stdin_pipe();
        // Close the question UI right away either way.
        this._closeDialog('_pairDialog');
        this._dropPairNote();
        if (!pipe)
            return;
        try {
            const data = new TextEncoder().encode(yes ? 'y\n' : 'n\n');
            let off = 0;
            while (off < data.length)
                off += await writeBytes(pipe, data.subarray(off), this._cancellable);
        } catch (e) {
            if (!isCancelled(e) && !this._destroyed)
                this._setError(`Could not answer the pairing question: ${e.message}`);
        }
    }

    _openPairDialog() {
        if (this._pairDialog || !this._indicator)
            return;
        this._indicator.menu.close();
        const dialog = new ModalDialog.ModalDialog({styleClass: 'clipsync-pair-dialog', destroyOnClose: true});
        const box = new St.BoxLayout({orientation: Clutter.Orientation.VERTICAL, style: 'spacing: 10px; min-width: 360px;'});
        box.add_child(new St.Label({text: 'Pair new phone', x_align: Clutter.ActorAlign.CENTER, style: 'font-weight: bold; font-size: 14pt;'}));
        box.add_child(new St.Label({text: this._pair.name ?? 'Phone', x_align: Clutter.ActorAlign.CENTER}));
        // Disable Pango ellipsizing and avoid CSS letter-spacing so the 6th digit is never truncated as "XXX XX…".
        const codeLabel = new St.Label({
            text: this._pair.code ?? '',
            x_align: Clutter.ActorAlign.CENTER,
            x_expand: true,
            style: 'font-family: monospace; font-size: 32px; font-weight: bold; padding: 8px 16px;',
        });
        codeLabel.clutter_text.ellipsize = Pango.EllipsizeMode.NONE;
        codeLabel.clutter_text.line_wrap = false;
        box.add_child(codeLabel);
        box.add_child(new St.Label({text: 'Click Match — Pair if this code matches the one on your phone.', x_align: Clutter.ActorAlign.CENTER}));
        dialog.contentLayout.add_child(box);
        dialog.setButtons([
            {label: 'Deny (Esc)', action: () => this._answerPairing(false), key: Clutter.KEY_Escape},
            {label: 'Match — Pair', action: () => this._answerPairing(true), default: true},
        ]);
        dialog.connect('closed', () => {
            if (this._pairDialog === dialog)
                this._pairDialog = null;
        });
        this._pairDialog = dialog;
        if (!dialog.open(global.get_current_time()))
            this._closeDialog('_pairDialog');
    }

    // ------------------------------------------------------------ dialogs
    _showDeviceDialog(device) {
        this._closeDialog('_deviceDialog');
        this._indicator?.menu.close();
        const dialog = new ModalDialog.ModalDialog({styleClass: 'clipsync-device-dialog', destroyOnClose: true});
        const box = new St.BoxLayout({orientation: Clutter.Orientation.VERTICAL, style: 'spacing: 6px; min-width: 380px;'});
        const rows = [
            [device.name, 'font-weight: bold; font-size: 14pt;'],
            [`Status: ${this._isConnected(device) ? 'Connected' : 'Offline'}`, ''],
            [`Device ID: ${device.id}`, 'font-family: monospace;'],
            [`Paired at: ${device.paired_at} (UTC)`, ''],
            [`Last seen: ${device.last_seen} (UTC)`, ''],
        ];
        for (const [text, style] of rows) {
            const l = new St.Label({text, style});
            l.clutter_text.line_wrap = true;
            l.clutter_text.line_wrap_mode = Pango.WrapMode.WORD_CHAR;
            box.add_child(l);
        }
        dialog.contentLayout.add_child(box);
        dialog.setButtons([
            {label: 'Close (Esc)', action: () => this._closeDialog('_deviceDialog'), key: Clutter.KEY_Escape},
            {
                label: 'Revoke device',
                action: () => {
                    this._closeDialog('_deviceDialog');
                    this._revoke(device);
                },
            },
        ]);
        dialog.connect('closed', () => {
            if (this._deviceDialog === dialog)
                this._deviceDialog = null;
        });
        this._deviceDialog = dialog;
        if (!dialog.open(global.get_current_time()))
            this._closeDialog('_deviceDialog');
    }

    _showLogsDialog() {
        if (this._logsDialog)
            return;
        this._indicator?.menu.close();
        const dialog = new ModalDialog.ModalDialog({styleClass: 'clipsync-logs-dialog', destroyOnClose: true});
        dialog.contentLayout.add_child(new St.Label({text: 'ClipSync — logs & errors', style: 'font-weight: bold; font-size: 13pt;'}));
        const scroll = new St.ScrollView({
            style: 'width: 560px; height: 300px;',
            hscrollbar_policy: St.PolicyType.NEVER,
            vscrollbar_policy: St.PolicyType.AUTOMATIC,
            overlay_scrollbars: true,
        });
        const label = new St.Label({
            text: this._logs.length ? this._logs.join('\n') : 'No log lines yet.',
            x_expand: true,
            style: 'font-family: monospace; font-size: 9pt;',
        });
        label.clutter_text.line_wrap = true;
        label.clutter_text.line_wrap_mode = Pango.WrapMode.WORD_CHAR;
        label.clutter_text.ellipsize = Pango.EllipsizeMode.NONE;
        const inner = new St.BoxLayout({orientation: Clutter.Orientation.VERTICAL, x_expand: true});
        inner.add_child(label);
        scroll.set_child(inner);
        dialog.contentLayout.add_child(scroll);
        dialog.setButtons([
            {
                label: 'Clear logs',
                action: () => {
                    this._logs = [];
                    label.text = 'No log lines yet.';
                },
            },
            {
                label: 'Copy logs',
                action: () => {
                    this._copy(this._logs.join('\n'));
                    this._notify('Logs copied to the clipboard.');
                },
            },
            {label: 'Close (Esc)', action: () => this._closeDialog('_logsDialog'), key: Clutter.KEY_Escape},
        ]);
        dialog.connect('closed', () => {
            if (this._logsDialog === dialog) {
                this._logsDialog = null;
                this._logsLabel = null;
                this._logsScroll = null;
            }
        });
        this._logsDialog = dialog;
        this._logsLabel = label;
        this._logsScroll = scroll;
        if (!dialog.open(global.get_current_time()))
            this._closeDialog('_logsDialog');
    }

    // ------------------------------------------------------------ panel + menu
    _buildIndicator() {
        this._indicator = new PanelMenu.Button(0.0, 'ClipSync', false);
        const box = new St.BoxLayout({style_class: 'panel-status-menu-box'});
        this._icon = new St.Icon({icon_name: 'phone-symbolic', style_class: 'system-status-icon'});
        this._label = new St.Label({y_align: Clutter.ActorAlign.CENTER, visible: false, style: 'margin-left: 4px;'});
        this._label.clutter_text.ellipsize = Pango.EllipsizeMode.NONE;
        box.add_child(this._icon);
        box.add_child(this._label);
        this._indicator.add_child(box);

        const menu = this._indicator.menu;
        const add = (text, fn, opts = {}) => {
            const item = new PopupMenu.PopupMenuItem(text, opts);
            if (fn)
                item.connect('activate', fn);
            menu.addMenuItem(item);
            return item;
        };

        this._statusItem = add('Starting…', null, {reactive: false, can_focus: false});
        this._statusItem.label.style = 'font-weight: bold;';
        this._errorItem = add('', () => this._showLogsDialog());
        this._errorItem.visible = false;
        this._clearErrorItem = add('Clear error', () => {
            this._error = null;
            this._update();
        });
        this._clearErrorItem.visible = false;
        menu.addMenuItem(new PopupMenu.PopupSeparatorMenuItem());

        this._syncSwitch = new PopupMenu.PopupSwitchMenuItem('Sync clipboard', true);
        this._syncSwitch.connect('toggled', (_i, state) => {
            this._syncEnabled = state;
        });
        menu.addMenuItem(this._syncSwitch);
        this._sendItem = add('Send clipboard now', () => this._sendNow());
        this._sendFileItem = add('Send file…', () => this._pickAndSendFiles());
        menu.addMenuItem(new PopupMenu.PopupSeparatorMenuItem());

        this._pairItem = add('Pair new phone…', () => this._startPairing());
        this._pairedMenu = new PopupMenu.PopupSubMenuMenuItem('Paired devices (0)');
        menu.addMenuItem(this._pairedMenu);
        menu.addMenuItem(new PopupMenu.PopupSeparatorMenuItem());

        this._serverMenu = new PopupMenu.PopupSubMenuMenuItem('Server & diagnostics');
        const sub = this._serverMenu.menu;
        this._fpItem = new PopupMenu.PopupMenuItem('FP: …');
        this._fpItem.connect('activate', () => {
            if (!this._fingerprint)
                return;
            this._copy(this._fingerprint);
            this._notify('Server fingerprint copied to the clipboard.');
        });
        sub.addMenuItem(this._fpItem);
        this._mdnsItem = new PopupMenu.PopupMenuItem('Discovery (Avahi): unknown', {reactive: false, can_focus: false});
        sub.addMenuItem(this._mdnsItem);
        const logs = new PopupMenu.PopupMenuItem('View logs & errors…');
        logs.connect('activate', () => this._showLogsDialog());
        sub.addMenuItem(logs);
        const restart = new PopupMenu.PopupMenuItem('Restart server');
        restart.connect('activate', () => this._restart());
        sub.addMenuItem(restart);
        this._toggleItem = new PopupMenu.PopupMenuItem('Stop server');
        this._toggleItem.connect('activate', () => {
            if (['running', 'external', 'starting'].includes(this._state))
                this._stop();
            else
                this._start([]);
        });
        sub.addMenuItem(this._toggleItem);
        menu.addMenuItem(this._serverMenu);

        menu.connect('open-state-changed', (_m, open) => {
            if (open && ['running', 'external'].includes(this._state))
                this._loadDevices();
        });
        Main.panel.addToStatusArea(this.uuid, this._indicator);
    }

    _update() {
        if (this._destroyed || !this._indicator)
            return;
        const up = ['running', 'external'].includes(this._state);
        const connected = this._devices.filter(d => this._isConnected(d));

        let text;
        switch (this._state) {
        case 'starting': text = 'Starting…'; break;
        case 'stopped': text = 'Stopped'; break;
        case 'failed': text = 'Failed to start / crashed'; break;
        default:
            if (this._pair.code)
                text = `Pairing code: ${this._pair.code} — confirm on both devices`;
            else if (this._pair.open)
                text = this._mdns === false
                    ? 'Pairing open — phone cannot auto-discover (Avahi off)'
                    : 'Pairing open — laptop is visible to the phone';
            else if (this._connected.size > 0)
                text = `Connected: ${connected.length ? connected.map(d => d.name).join(', ') : `${this._connected.size} device(s)`}`;
            else
                text = 'Waiting for phone';
        }
        this._statusItem.label.text = text;

        // icon + panel label
        const pairing = this._pair.open || this._pair.code;
        this._icon.icon_name = pairing ? 'emblem-synchronizing-symbolic' : this._error ? 'dialog-warning-symbolic' : 'phone-symbolic';
        let label = '';
        if (this._pair.code)
            label = `Code: ${this._pair.code}`;
        else if (this._pair.open)
            label = 'Pairing';
        else if (connected.length) {
            const first = connected[0].name;
            label = first.length > 18 ? `${first.slice(0, 18)}…` : first;
            if (connected.length > 1)
                label += ` +${connected.length - 1}`;
        } else if (this._connected.size > 0)
            label = `${this._connected.size} connected`;
        else if (this._error)
            label = 'Error';
        this._label.text = label;
        this._label.visible = label !== '';

        this._errorItem.visible = !!this._error;
        this._clearErrorItem.visible = !!this._error;
        if (this._error)
            this._errorItem.label.text = `⚠ ${this._error}`;

        this._sendItem.setSensitive(up);
        this._sendFileItem.setSensitive(up);
        this._pairItem.setSensitive(up && !pairing);
        this._fpItem.label.text = this._fingerprint ? `FP: ${this._fingerprint.slice(0, 23)}…` : 'FP: (not available)';
        this._fpItem.setSensitive(!!this._fingerprint);
        this._mdnsItem.label.text = `Discovery (Avahi): ${this._mdns === true ? 'announcing' : this._mdns === false ? 'off' : 'unknown'}`;
        this._toggleItem.label.text = ['running', 'external', 'starting'].includes(this._state) ? 'Stop server' : 'Start server';

        this._pairedMenu.label.text = `Paired devices (${this._devices.length})`;
        const key = JSON.stringify(this._devices.map(d => [d.id, d.name, this._isConnected(d)]));
        if (key !== this._devicesKey) {
            this._devicesKey = key;
            const sub = this._pairedMenu.menu;
            sub.removeAll();
            if (this._devices.length === 0) {
                sub.addMenuItem(new PopupMenu.PopupMenuItem('No paired devices', {reactive: false, can_focus: false}));
            } else {
                for (const d of this._devices) {
                    const item = new PopupMenu.PopupMenuItem(`${this._isConnected(d) ? '●' : '○'}  ${d.name}  ·  ${d.id.slice(0, 8)}`);
                    item.connect('activate', () => this._showDeviceDialog(d));
                    sub.addMenuItem(item);
                }
            }
        }
    }
}