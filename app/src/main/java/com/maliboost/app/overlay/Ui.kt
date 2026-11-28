package com.maliboost.app.overlay

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/** Tiny view kit for the in-game menu (Compose isn't practical inside a service window). */
internal object Ui {
    const val BG = 0xF20B1020.toInt()
    const val SURFACE = 0xFF161D33.toInt()
    const val STROKE = 0x33FFFFFF
    const val ACCENT = 0xFF32D4FF.toInt()
    const val ACCENT2 = 0xFF7C5CFF.toInt()
    const val TEXT = 0xFFE8ECF8.toInt()
    const val MUTED = 0xFF8A93AD.toInt()

    fun Context.dp(v: Number) = (v.toFloat() * resources.displayMetrics.density).toInt()

    fun rounded(color: Int, radius: Float, stroke: Int = 0, strokeW: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
        if (strokeW > 0) setStroke(strokeW, stroke)
    }

    fun gradient(radius: Float) = GradientDrawable(
        GradientDrawable.Orientation.TL_BR, intArrayOf(ACCENT2, ACCENT)
    ).apply { cornerRadius = radius }

    fun Context.label(text: String, size: Float = 13f, color: Int = TEXT, bold: Boolean = false) =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

    fun Context.sectionTitle(text: String) = label(text.uppercase(), 11f, MUTED, bold = true).apply {
        letterSpacing = 0.08f
        setPadding(0, dp(14), 0, dp(6))
    }

    /** Segmented control. Returns the container; [onPick] gets the index. */
    fun Context.segmented(
        options: List<String>, selected: Int, enabled: List<Boolean> = options.map { true },
        onPick: (Int) -> Unit,
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(SURFACE, dp(12).toFloat())
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        options.forEachIndexed { i, text ->
            val on = i == selected
            val tv = label(text, 13f, if (on) Color.BLACK else if (enabled[i]) TEXT else MUTED, bold = on).apply {
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(9), dp(6), dp(9))
                background = if (on) gradient(dp(10).toFloat()) else null
                alpha = if (enabled[i]) 1f else 0.45f
                isEnabled = enabled[i]
                setOnClickListener { onPick(i) }
            }
            row.addView(tv, LinearLayout.LayoutParams(0, -2, 1f))
        }
        return row
    }

    /** iOS/Material-ish toggle row. */
    fun Context.toggleRow(title: String, subtitle: String?, on: Boolean, onChange: (Boolean) -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(label(title, 15f, TEXT, bold = true))
        if (subtitle != null) texts.addView(label(subtitle, 12f, MUTED))
        row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        val track = LinearLayout(this).apply {
            gravity = if (on) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.START or Gravity.CENTER_VERTICAL
            background = if (on) gradient(dp(14).toFloat()) else rounded(SURFACE, dp(14).toFloat(), STROKE, dp(1))
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        val knob = View(this).apply {
            background = rounded(if (on) Color.WHITE else MUTED, dp(11).toFloat())
            backgroundTintList = null
        }
        track.addView(knob, LinearLayout.LayoutParams(dp(22), dp(22)))
        row.addView(track, LinearLayout.LayoutParams(dp(50), dp(28)))
        row.setOnClickListener { onChange(!on) }
        return row
    }

    fun Context.pillButton(text: String, filled: Boolean, onClick: () -> Unit) =
        label(text, 14f, if (filled) Color.BLACK else TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = if (filled) gradient(dp(14).toFloat()) else rounded(SURFACE, dp(14).toFloat(), STROKE, dp(1))
            setOnClickListener { onClick() }
        }

    @Suppress("unused")
    fun tint(c: Int) = ColorStateList.valueOf(c)
}
