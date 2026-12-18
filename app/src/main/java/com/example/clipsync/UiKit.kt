package com.example.clipsync

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

// Every color in the app lives here. Change a hex value to re-theme everything.
object Palette {
    val bg = Color.parseColor("#0A1428")            // deep navy background
    val surface = Color.parseColor("#122240")       // cards
    val surfaceAlt = Color.parseColor("#1B2F55")    // rows and inputs
    val outline = Color.parseColor("#2A4170")
    val primary = Color.parseColor("#3D8BFF")
    val primaryDeep = Color.parseColor("#1F5FD6")
    val textPrimary = Color.parseColor("#EAF0FF")
    val textSecondary = Color.parseColor("#8FA6CF")
    val success = Color.parseColor("#2ECC8F")
    val successDeep = Color.parseColor("#1E9E6B")
    val danger = Color.parseColor("#FF6B7A")
    val dangerDeep = Color.parseColor("#D03F52")
}

enum class ButtonStyle { PRIMARY, SECONDARY, DANGER }

class UiKit(private val ctx: Context) {

    companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }

    private val density = ctx.resources.displayMetrics.density

    fun dp(x: Int): Int = (x * density).toInt()

    fun params(width: Int = MATCH, height: Int = WRAP, topDp: Int = 0) =
        LinearLayout.LayoutParams(width, height).apply { topMargin = dp(topDp) }

    fun rounded(
        fill: Int, radiusDp: Int,
        strokeColor: Int = Color.TRANSPARENT, strokeDp: Int = 0
    ) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusDp * density
        setColor(fill)
        if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
    }

    // ---------- text ----------
    fun text(s: String, sizeSp: Float, color: Int, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            text = s
            textSize = sizeSp
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    fun title(s: String) = text(s, 26f, Palette.textPrimary, true)
    fun caption(s: String) = text(s, 13f, Palette.textSecondary)
    fun sectionLabel(s: String) =
        text(s.uppercase(), 12f, Palette.textSecondary, true).apply { letterSpacing = 0.1f }

    // ---------- containers ----------
    fun card(): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = rounded(Palette.surface, 20)
        layoutParams = params(topDp = 16)
    }

    // ---------- inputs and buttons ----------
    fun input(hint: String): EditText = EditText(ctx).apply {
        this.hint = hint
        setHintTextColor(Palette.textSecondary)
        setTextColor(Palette.textPrimary)
        textSize = 15f
        setSingleLine()
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        background = rounded(Palette.surfaceAlt, 14, Palette.outline, 1)
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }

    fun button(label: String, style: ButtonStyle = ButtonStyle.PRIMARY, onClick: () -> Unit): TextView {
        val (fill, textColor, stroke) = when (style) {
            ButtonStyle.PRIMARY -> Triple(Palette.primary, Color.WHITE, Color.TRANSPARENT)
            ButtonStyle.SECONDARY -> Triple(Palette.surfaceAlt, Palette.textPrimary, Color.TRANSPARENT)
            ButtonStyle.DANGER -> Triple(Color.TRANSPARENT, Palette.danger, Palette.danger)
        }
        return TextView(ctx).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(textColor)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = RippleDrawable(
                ColorStateList.valueOf(0x33FFFFFF),
                rounded(fill, 24, stroke, if (stroke != Color.TRANSPARENT) 1 else 0),
                rounded(Color.BLACK, 24)   // mask: keeps the ripple inside the pill
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    // ---------- one row of the laptop list ----------
    fun deviceRow(d: PairedDevice, selected: Boolean, onSelect: () -> Unit, onForget: () -> Unit): View {
        val info = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(d.name, 16f, Palette.textPrimary, true))
            addView(caption(d.ip))
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(10), dp(10))
            background = rounded(
                Palette.surfaceAlt, 14,
                if (selected) Palette.primary else Color.TRANSPARENT,
                if (selected) 2 else 0
            )
            layoutParams = params(topDp = 8)
            isClickable = true
            setOnClickListener { onSelect() }
            addView(info, LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(button("Forget", ButtonStyle.DANGER) { onForget() })
        }
    }

    // ---------- one row of the "Nearby laptops" list ----------
    fun nearbyRow(name: String, ip: String, onPair: () -> Unit): View {
        val info = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(name, 16f, Palette.textPrimary, true))
            addView(caption(ip))
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(10), dp(10))
            background = rounded(Palette.surfaceAlt, 14)
            layoutParams = params(topDp = 8)
            addView(info, LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(button("Pair") { onPair() })
        }
    }
}