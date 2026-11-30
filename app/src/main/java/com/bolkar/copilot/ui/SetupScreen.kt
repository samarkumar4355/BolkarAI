package com.bolkar.copilot.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Plain-language setup. Permissions are requested only after their explanation. */
object SetupScreen {
    fun create(context: Context, step: Int, hindi: Boolean, next: () -> Unit, skip: () -> Unit, language: (Boolean) -> Unit): View {
        fun dp(n: Int) = (n * context.resources.displayMetrics.density).toInt()
        val titles = listOf("Meet PIP.", "Let’s hear you.", "A little help, anywhere.", "Help with your screen.", "You’re all set.")
        val descriptions = listOf(
            "Your little companion for everyday things. Speak naturally, take things one step at a time, and stay in control.",
            "Microphone access lets PIP listen for ‘Hey PIP’ on this phone. The wake model downloads once when PIP first starts; wake-up stays on-device, with Android’s microphone indicator visible. You can pause listening anytime.",
            "Allow PIP to appear over other apps after you call it. The mascot stays hidden while idle and appears when you say ‘Hey PIP’ or tap Talk to PIP.",
            "Screen assistance uses Android Accessibility to read labels and fill fields in other apps. Enable it only if you want this feature. PIP pauses on detected sensitive screens.",
            "Try ‘Hey PIP, what time is it?’ PIP can handle helpful phone tasks on-device. More advanced BolKar assistance will appear automatically when it’s ready."
        )
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(48), dp(28), dp(28))
        }
        fun text(value: String, size: Float, color: String) = TextView(context).apply {
            text = value; textSize = size; setTextColor(Color.parseColor(color))
            setPadding(0, dp(12), 0, dp(12))
        }
        root.addView(text("BOLKAR  /  GETTING STARTED", 12f, "#7C6C94"))
        root.addView(PixelMascotView(context).apply {
            spriteSizeDp = 144
            mood = if (step == 1) "listening" else "idle"
        }, LinearLayout.LayoutParams(dp(176), dp(176)))
        root.addView(text(titles[step], 32f, "#2B2340").apply { typeface = Typeface.DEFAULT_BOLD })
        root.addView(text(descriptions[step], 17f, "#655E74").apply { setLineSpacing(dp(4).toFloat(), 1f) })
        if (step == 0) {
            val row = LinearLayout(context)
            listOf(false to "English", true to "हिन्दी").forEach { (value, label) ->
                row.addView(Button(context).apply {
                    text = if (hindi == value) "✓ $label" else label
                    isAllCaps = false
                    setOnClickListener { language(value) }
                }, LinearLayout.LayoutParams(0, dp(52), 1f))
            }
            root.addView(row)
        }
        root.addView(Button(context).apply {
            text = listOf("Get started", "Allow microphone", "Allow floating companion", "Open accessibility settings", "Meet your companion")[step]
            isAllCaps = false
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#7356A8"))
            setOnClickListener { next() }
        }, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(24) })
        if (step in 1..3) root.addView(Button(context).apply {
            text = "Not now"; isAllCaps = false
            setOnClickListener { skip() }
        }, LinearLayout.LayoutParams(-1, dp(52)))
        root.addView(text("${step + 1} of 5", 12f, "#877D97"))
        return ScrollView(context).apply { setBackgroundColor(Color.parseColor("#FAF8FD")); isFillViewport = true; fitsSystemWindows = true; addView(root) }
    }
}
