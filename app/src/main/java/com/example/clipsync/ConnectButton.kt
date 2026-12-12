package com.example.clipsync

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils

enum class ConnState { NO_DEVICE, IDLE, CONNECTING, CONNECTED, ERROR }

/** The big round button: a filled disc with a glowing ring around it. */
class ConnectButton(context: Context) : FrameLayout(context) {

    private data class Look(
        val top: Int, val bottom: Int, val ring: Int, val label: String, val tappable: Boolean
    )

    private val ring = View(context)
    private val disc = TextView(context)
    private var pulse: ObjectAnimator? = null
    private val resetToIdle = Runnable { setState(ConnState.IDLE) }

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    init {
        addView(ring, LayoutParams(dp(240), dp(240), Gravity.CENTER))
        addView(disc, LayoutParams(dp(188), dp(188), Gravity.CENTER))
        disc.gravity = Gravity.CENTER
        disc.textSize = 22f
        disc.typeface = Typeface.DEFAULT_BOLD
        disc.setTextColor(Color.WHITE)
        disc.isClickable = true
        disc.isFocusable = true
        setState(ConnState.IDLE)
    }

    fun onTap(action: () -> Unit) {
        disc.setOnClickListener { action() }
    }

    /** [autoResetMs] > 0 returns the button to IDLE after that many milliseconds. */
    fun setState(state: ConnState, autoResetMs: Long = 0L) {
        removeCallbacks(resetToIdle)
        pulse?.cancel()
        pulse = null
        ring.scaleX = 1f
        ring.scaleY = 1f
        ring.alpha = 1f

        val look = when (state) {
            ConnState.NO_DEVICE -> Look(Palette.primary, Palette.primaryDeep, Palette.primary, "Pair\nlaptop", true)
            ConnState.IDLE -> Look(Palette.primary, Palette.primaryDeep, Palette.primary, "Connect", true)
            ConnState.CONNECTING -> Look(Palette.primaryDeep, Palette.primaryDeep, Palette.primary, "Connecting…", false)
            ConnState.CONNECTED -> Look(Palette.success, Palette.successDeep, Palette.success, "Connected\n✓", true)
            ConnState.ERROR -> Look(Palette.danger, Palette.dangerDeep, Palette.danger, "Retry", true)
        }

        disc.text = look.label
        disc.isEnabled = look.tappable
        disc.background = RippleDrawable(
            ColorStateList.valueOf(0x33FFFFFF),
            oval(look.top, look.bottom),
            oval(Color.BLACK, Color.BLACK)
        )
        ring.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(dp(3), ColorUtils.setAlphaComponent(look.ring, 0x90))
        }

        if (state == ConnState.CONNECTING) {
            pulse = ObjectAnimator.ofPropertyValuesHolder(
                ring,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.08f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.08f),
                PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.35f)
            ).apply {
                duration = 800
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                start()
            }
        }
        if (autoResetMs > 0) postDelayed(resetToIdle, autoResetMs)
    }

    private fun oval(top: Int, bottom: Int) =
        GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, bottom)).apply {
            shape = GradientDrawable.OVAL
        }

    override fun onDetachedFromWindow() {
        pulse?.cancel()
        removeCallbacks(resetToIdle)
        super.onDetachedFromWindow()
    }
}