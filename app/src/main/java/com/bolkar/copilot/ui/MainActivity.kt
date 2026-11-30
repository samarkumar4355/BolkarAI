package com.bolkar.copilot.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.bolkar.copilot.R
import com.bolkar.copilot.ai.AiReasoningEngine
import com.bolkar.copilot.data.AppPreferences
import com.bolkar.copilot.data.LlmProvider
import com.bolkar.copilot.service.BolKarAccessibilityService
import com.bolkar.copilot.service.FloatingOrbService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : Activity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: AppPreferences
    private lateinit var aiEngine: AiReasoningEngine

    private lateinit var btnToggleOrb: Button
    private lateinit var permissionsContainer: LinearLayout
    private lateinit var tvSubtitle: TextView
    private lateinit var etWakeName: EditText
    private lateinit var btnLanguage: Button

    private val providerButtons = mutableMapOf<LlmProvider, TextView>()
    private lateinit var etApiKey: EditText
    private lateinit var etModelId: EditText
    private lateinit var tvBaseUrlLabel: TextView
    private lateinit var etBaseUrl: EditText
    private lateinit var tvApiTestResult: TextView
    private var isApiKeyVisible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(245, 247, 244)
        window.navigationBarColor = Color.rgb(245, 247, 244)
        window.decorView.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
            android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        prefs = AppPreferences(this)
        aiEngine = AiReasoningEngine(prefs)

        if (prefs.onboardingComplete) showDashboard() else showSetup()
    }

    override fun onResume() {
        super.onResume()
        if (!prefs.onboardingComplete) {
            if (prefs.onboardingStep == 1 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) prefs.onboardingStep = 2
            if (prefs.onboardingStep == 2 && Settings.canDrawOverlays(this)) prefs.onboardingStep = 3
            if (prefs.onboardingStep == 3 && BolKarAccessibilityService.isServiceConnected()) prefs.onboardingStep = 4
            showSetup()
            return
        }
        refreshStates()
        // Auto-start Siri-style Always-On Wake Word overlay with zero clicks when permissions are ready
        if (prefs.alwaysOnWakeWord &&
            Settings.canDrawOverlays(this) &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            !FloatingOrbService.isRunning
        ) {
            startFloatingOrb(autoStartVoice = false)
        }
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun showDashboard() {
        setContentView(buildMinimalDashboard())
        loadSelectedProviderIntoForm(prefs.selectedProvider)
        refreshStates()
    }

    private fun showSetup() {
        setContentView(SetupScreen.create(this, prefs.onboardingStep, prefs.voiceLanguageCode.startsWith("hi"), next = {
            when (prefs.onboardingStep) {
                0 -> { prefs.onboardingStep = 1; showSetup() }
                1 -> requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 202)
                2 -> startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                3 -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                else -> {
                    prefs.onboardingComplete = true
                    showDashboard()
                    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 206)
                    }
                }
            }
        }, skip = {
            prefs.onboardingStep++
            showSetup()
        }, language = { hindi ->
            prefs.voiceLanguageCode = if (hindi) "hi-IN" else "en-IN"
            showSetup()
        }))
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun roundedBg(
        fillHex: String,
        radiusDp: Int,
        strokeHex: String? = null,
        strokeWidthDp: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null && strokeWidthDp > 0) {
                setStroke(dp(strokeWidthDp), Color.parseColor(strokeHex))
            }
        }
    }

    private fun buildMinimalDashboard(): View {
        val home = buildDashboardContent() as ScrollView
        val homeRoot = home.getChildAt(0) as LinearLayout
        val settingsRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(24))
            addView(label("Settings", 28, "#2B2340"))
            addView(label("A companion that fits your day.", 15, "#6D657B"))
        }
        while (homeRoot.childCount > 3) {
            val view = homeRoot.getChildAt(3)
            homeRoot.removeView(view)
            settingsRoot.addView(view)
        }
        val settings = ScrollView(this).apply { addView(settingsRoot) }
        val activity = ScrollView(this).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(20), dp(20), dp(24))
                addView(label("Your activity", 28, "#2B2340"))
                addView(label("A little record of the help you’ve asked for.", 15, "#6D657B"))
                addView(buildHistoryContent())
            })
        }
        val pages = listOf(home, activity, settings)
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.WHITE)
        }
        val buttons = mutableListOf<Button>()
        fun select(index: Int) {
            container.removeAllViews()
            pages[index].parent?.let { (it as android.view.ViewGroup).removeView(pages[index]) }
            container.addView(pages[index], LinearLayout.LayoutParams(-1, -1))
            buttons.forEachIndexed { i, button ->
                button.setTextColor(Color.parseColor(if (i == index) "#674A9B" else "#7D7589"))
                button.background = roundedBg(if (i == index) "#EDE5F7" else "#FFFFFF", 14)
            }
        }
        listOf("Home", "Activity", "Settings").forEachIndexed { index, title ->
            val button = Button(this).apply {
                text = title; isAllCaps = false; textSize = 13f
                setOnClickListener { select(index) }
            }
            buttons.add(button)
            nav.addView(button, LinearLayout.LayoutParams(0, dp(52), 1f))
        }
        select(0)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setBackgroundColor(Color.parseColor("#FAF8FD"))
            addView(container, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(nav)
        }
    }

    private fun buildDashboardContent(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#FAF8FD"))
            isFillViewport = true
            fitsSystemWindows = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(32))
        }
        val brand = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        brand.addView(label("PIP", 26, "#2B2340"))
        brand.addView(label("  by BolKar", 13, "#887C98"))
        root.addView(brand)

        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#EEE5FC"), Color.parseColor("#F7F2FD"))).apply { cornerRadius = dp(24).toFloat() }
            setPadding(dp(22), dp(18), dp(22), dp(18))
        }
        root.addView(hero, sectionParams())
        hero.addView(PixelMascotView(this).apply { spriteSizeDp = 112 }, LinearLayout.LayoutParams(dp(136), dp(136)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        hero.addView(label("A little help. A lighter day.", 25, "#2B2340").apply { gravity = Gravity.CENTER })
        tvSubtitle = label("", 14, "#6D5F80").apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(16)) }
        hero.addView(tvSubtitle)
        hero.addView(Button(this).apply {
            text = "Talk to PIP"
            isAllCaps = false
            textSize = 16f
            setTextColor(Color.WHITE)
            background = roundedBg("#7356A8", 14)
            setOnClickListener {
                if (Settings.canDrawOverlays(this@MainActivity) &&
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    prefs.alwaysOnWakeWord = true
                    startFloatingOrb(autoStartVoice = true)
                } else toggleFloatingOrbService()
            }
        }, LinearLayout.LayoutParams(-1, dp(56)))
        btnToggleOrb = Button(this).apply {
            isAllCaps = false
            setTextColor(Color.parseColor("#674A9B"))
            setOnClickListener { toggleFloatingOrbService() }
        }
        hero.addView(btnToggleOrb)
        btnLanguage = Button(this).apply {
            isAllCaps = false
            setTextColor(Color.parseColor("#674A9B"))
            background = roundedBg("#E5DAF4", 12)
            setOnClickListener {
                prefs.voiceLanguageCode = if (prefs.voiceLanguageCode.startsWith("hi")) "en-IN" else "hi-IN"
                updateLanguageButton()
                Toast.makeText(this@MainActivity, if (prefs.voiceLanguageCode.startsWith("hi")) "Hindi voice selected" else "English voice selected", Toast.LENGTH_SHORT).show()
            }
        }
        hero.addView(btnLanguage, sectionParams())

        val practice = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#FFFFFF", 20, "#D8E1D9", 1)
            setPadding(dp(18), dp(16), dp(18), dp(14))
        }
        root.addView(practice, sectionParams())
        practice.addView(label("Start with something simple", 19, "#2B2340"))
        practice.addView(label("“Hey PIP, what time is it?”\n“Hey PIP, open Maps.”\n“Hey PIP, help me with this form.”", 15, "#6D657B").apply { setLineSpacing(dp(8).toFloat(), 1f) })
        practice.addView(Button(this).apply {
            text = "Open practice form"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundedBg("#21624F", 12)
            setOnClickListener {
                saveCurrentFormToProvider(prefs.selectedProvider)
                if (Settings.canDrawOverlays(this@MainActivity) &&
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                ) startFloatingOrb(autoStartVoice = true)
                startActivity(Intent(this@MainActivity, DemoSandboxActivity::class.java))
            }
        }, sectionParams())
        permissionsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        addFold(root, "App permissions", permissionsContainer)
        val settings = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(buildWakeNameCard())
            addView(buildApiCard())
        }
        addFold(root, "Advanced · voice and AI", settings)
        addFold(root, "Pixel companion", buildMascotSettings())
        addFold(root, "Response benchmarks", buildBenchmarks())
        addFold(root, "Privacy", buildPrivacyContent())
        scroll.addView(root)
        return scroll
    }

    private fun sectionParams() = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) }

    private fun refreshMascot() {
        if (FloatingOrbService.isRunning) startService(Intent(this, FloatingOrbService::class.java).apply {
            action = FloatingOrbService.ACTION_REFRESH_WAKE_NAME
        })
    }

    private fun buildMascotSettings(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(12))
        addView(CheckBox(this@MainActivity).apply {
            text = "Keep the screen clear when idle"
            isChecked = prefs.hideMascotWhenIdle
            setOnCheckedChangeListener { _, checked -> prefs.hideMascotWhenIdle = checked; refreshMascot() }
        })
        addView(label("Say ‘Hey PIP’ to wake the assistant. The microphone notification remains available while voice wake-up is enabled.", 13, "#5C7567"))
        val preview = PixelMascotView(this@MainActivity).apply {
            spriteSizeDp = prefs.mascotSizeDp
            layoutParams = LinearLayout.LayoutParams(dp(80), dp(80))
        }
        addView(preview)
        val sizeLabel = label("Mascot size · ${prefs.mascotSizeDp} dp", 14, "#385848")
        addView(sizeLabel)
        addView(android.widget.SeekBar(this@MainActivity).apply {
            max = 32
            progress = prefs.mascotSizeDp - 40
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    prefs.mascotSizeDp = progress + 40
                    preview.spriteSizeDp = prefs.mascotSizeDp
                    sizeLabel.text = "Mascot size · ${prefs.mascotSizeDp} dp"
                }
                override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(bar: android.widget.SeekBar?) { refreshMascot() }
            })
        })
        addView(label("Drag the mascot to set its height. Choose its resting edge below.", 13, "#5C7567"))
        val choices = android.widget.RadioGroup(this@MainActivity)
        listOf("auto" to "Nearest edge", "left" to "Left edge", "right" to "Right edge").forEach { (value, title) ->
            choices.addView(android.widget.RadioButton(this@MainActivity).apply {
                text = title
                isChecked = prefs.mascotDockEdge == value
                setOnClickListener { prefs.mascotDockEdge = value; refreshMascot() }
            })
        }
        addView(choices)
        addView(Button(this@MainActivity).apply {
            text = "Reset size and position"
            isAllCaps = false
            setOnClickListener {
                prefs.mascotSizeDp = 48
                prefs.mascotDockEdge = "left"
                prefs.orbPositionX = 0
                prefs.orbPositionY = 96
                refreshMascot()
                recreate()
            }
        })
    }

    private fun buildBenchmarks(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(12))
        addView(label("Use BolKar normally, then refresh. Timings stay on this device and contain no transcripts or contacts. Speech includes the time spent speaking; response_ready starts after recognition finishes. Up to 100 samples per stage.", 13, "#385848"))
        addView(label("Targets: local parsing <500ms; cloud request <1500ms. These are targets, not measured guarantees. Cloud timing covers the full response.", 12, "#5C7567"))
        val report = label(prefs.benchmarkReport(), 12, "#385848")
        addView(report)
        addView(Button(this@MainActivity).apply {
            text = "Refresh measurements"
            isAllCaps = false
            setOnClickListener { report.text = prefs.benchmarkReport() }
        })
        addView(Button(this@MainActivity).apply {
            text = "Share timing report"
            isAllCaps = false
            setOnClickListener {
                val reportText = "BolKar latency report\nAndroid ${Build.VERSION.RELEASE} · ${Build.MANUFACTURER} ${Build.MODEL}\n${prefs.benchmarkReport()}"
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, reportText)
                }, "Share timing report"))
            }
        })
        addView(Button(this@MainActivity).apply {
            text = "Clear measurements"
            isAllCaps = false
            setOnClickListener { prefs.clearBenchmarks(); report.text = prefs.benchmarkReport() }
        })
    }

    private fun label(value: String, size: Int, color: String) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(Color.parseColor(color))
        if (size >= 20) typeface = Typeface.DEFAULT_BOLD
    }

    private fun addFold(root: LinearLayout, title: String, content: LinearLayout) {
        val toggle = Button(this).apply {
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
            background = roundedBg("#E6EEE6", 12)
            setTextColor(Color.rgb(25, 63, 49))
        }
        fun expand(open: Boolean) {
            toggle.text = if (open) "$title   −" else "$title   +"
            content.visibility = if (open) View.VISIBLE else View.GONE
            toggle.contentDescription = "$title, " + if (open) "expanded" else "collapsed"
        }
        toggle.setOnClickListener { expand(content.visibility != View.VISIBLE) }
        expand(false)
        root.addView(toggle, sectionParams())
        root.addView(content)
    }

    private fun buildHistoryContent(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(8), 0, 0)
        val items = prefs.getTaskHistory()
        if (items.isEmpty()) {
            addView(label("Your completed tasks will appear here.", 14, "#496359"))
        } else {
            items.take(8).forEach { entry ->
                addView(label(entry.substringAfter('|'), 14, "#284C3E").apply {
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = roundedBg("#FFFFFF", 10, "#D8E1D9", 1)
                }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
            }
        }
        addView(Button(this@MainActivity).apply {
            text = "Clear activity"
            isAllCaps = false
            setTextColor(Color.rgb(120, 57, 35))
            setOnClickListener {
                prefs.clearTaskHistory()
                Toast.makeText(this@MainActivity, "Activity cleared", Toast.LENGTH_SHORT).show()
                refreshStates()
            }
        })
    }

    private fun buildPrivacyContent(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBg("#FFFFFF", 16, "#D8E1D9", 1)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        addView(label("BolKar reads the active screen only while you ask it to help. PINs, passwords, OTPs, CVVs, and card numbers are kept out of the assistant flow.", 14, "#385848"))
        addView(label("Developer timing · ${prefs.latencySummary()}", 12, "#5C7567").apply {
            setPadding(0, dp(10), 0, 0)
        })
        addView(CheckBox(this@MainActivity).apply {
            text = "Hide BolKar on PIN, OTP, password, and CVV screens"
            isChecked = prefs.hideOnSensitiveScreens
            setTextColor(Color.parseColor("#385848"))
            setOnCheckedChangeListener { _, checked -> prefs.hideOnSensitiveScreens = checked }
        })
        addView(label("When enabled, the orb and listening loop pause automatically while a sensitive screen is detected.", 12, "#6B7F73"))
        addView(Button(this@MainActivity).apply {
            text = "Clear local activity"
            isAllCaps = false
            setOnClickListener {
                prefs.clearTaskHistory()
                Toast.makeText(this@MainActivity, "Local activity cleared", Toast.LENGTH_SHORT).show()
            }
        })
        addView(Button(this@MainActivity).apply {
            text = "Delete all local data"
            isAllCaps = false
            setOnClickListener {
                prefs.clearAllLocalData()
                Toast.makeText(this@MainActivity, "Local profile, keys, sessions, and activity deleted", Toast.LENGTH_LONG).show()
                refreshStates()
            }
        })
        addView(Button(this@MainActivity).apply {
            text = "Send feedback"
            isAllCaps = false
            setOnClickListener {
                val intent = Intent(Intent.ACTION_SENDTO).apply {
                    data = Uri.parse("mailto:")
                    putExtra(Intent.EXTRA_SUBJECT, "BolKar feedback")
                    putExtra(Intent.EXTRA_TEXT, "What happened?\nWhat did you expect?\n\nBolKar version: 1.0.0")
                }
                try { startActivity(intent) } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "No email app found", Toast.LENGTH_SHORT).show()
                }
            }
        })
    }

    private fun buildWakeNameCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#111827", 16, "#1F2937", 1)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(14)
            layoutParams = lp
        }

        val header = TextView(this).apply {
            text = "What should I listen for?"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(8))
        }

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        etWakeName = makeEditText("Nova, BolKar, Jarvis...").apply {
            setText(prefs.assistantName)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                rightMargin = dp(8)
            }
        }

        val btnSetName = Button(this).apply {
            text = "Set Name"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg("#7C3AED", 10)
            layoutParams = LinearLayout.LayoutParams(dp(92), dp(42))
            setOnClickListener {
                applyWakeName(etWakeName.text.toString())
            }
        }

        inputRow.addView(etWakeName)
        inputRow.addView(btnSetName)

        // Quick 1-tap preset chips
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val presets = listOf("PIP", "BolKar", "Nova")
        for ((idx, preset) in presets.withIndex()) {
            val chip = TextView(this).apply {
                text = "Hey $preset"
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#E2E8F0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                background = roundedBg("#1E293B", 10, "#334155", 1)
                setPadding(dp(8), dp(7), dp(8), dp(7))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < presets.lastIndex) rightMargin = dp(8)
                }
                setOnClickListener {
                    etWakeName.setText(preset)
                    applyWakeName(preset)
                }
            }
            presetRow.addView(chip)
        }

        card.addView(header)
        card.addView(inputRow)
        card.addView(presetRow)
        return card
    }

    private fun applyWakeName(rawName: String) {
        val clean = rawName.trim()
            .removePrefix("Hey ")
            .removePrefix("hey ")
            .trim()
            .ifBlank { "Nova" }
        prefs.assistantName = clean
        etWakeName.setText(clean)
        refreshStates()
        if (FloatingOrbService.isRunning) {
            val intent = Intent(this, FloatingOrbService::class.java).apply {
                action = FloatingOrbService.ACTION_REFRESH_WAKE_NAME
            }
            startService(intent)
        }
        refreshStates()
        Toast.makeText(this, "Wake word set: Say \"Hey $clean\"", Toast.LENGTH_SHORT).show()
    }

    private fun buildApiCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#111827", 16, "#1F2937", 1)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(16)
            layoutParams = lp
        }

        val cardTitle = TextView(this).apply {
            text = "AI connection"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(10))
        }

        // Provider Selector Row
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val shortLabels = mapOf(
            LlmProvider.GEMINI to "Gemini",
            LlmProvider.GROQ to "Groq",
            LlmProvider.OPENAI to "OpenAI",
            LlmProvider.CUSTOM to "Custom"
        )

        for (provider in LlmProvider.values()) {
            val tab = TextView(this).apply {
                text = shortLabels[provider] ?: provider.name
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(6), dp(9), dp(6), dp(9))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (provider != LlmProvider.CUSTOM) rightMargin = dp(6)
                }
                setOnClickListener {
                    saveCurrentFormToProvider(prefs.selectedProvider)
                    prefs.selectedProvider = provider
                    loadSelectedProviderIntoForm(provider)
                }
            }
            providerButtons[provider] = tab
            tabRow.addView(tab)
        }

        // API Key Row
        val apiKeyLabel = makeFieldLabel("API Key")
        val apiKeyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        etApiKey = makeEditText("Paste API key...").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                rightMargin = dp(8)
            }
        }

        val btnShowHide = Button(this).apply {
            text = "Show"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = roundedBg("#1E293B", 10, "#334155", 1)
            layoutParams = LinearLayout.LayoutParams(dp(66), dp(44))
            setOnClickListener {
                isApiKeyVisible = !isApiKeyVisible
                etApiKey.inputType = if (isApiKeyVisible) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                etApiKey.setSelection(etApiKey.text.length)
                text = if (isApiKeyVisible) "Hide" else "Show"
            }
        }
        apiKeyRow.addView(etApiKey)
        apiKeyRow.addView(btnShowHide)

        // Model ID
        val modelLabel = makeFieldLabel("Model")
        etModelId = makeEditText("gemini-3.5-flash-lite")

        // Base URL (shown cleanly for Custom provider)
        tvBaseUrlLabel = makeFieldLabel("Base URL")
        etBaseUrl = makeEditText("https://...")

        // Save + Test Row
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }

        val btnSave = Button(this).apply {
            text = "Save"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg("#2563EB", 10)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                rightMargin = dp(8)
            }
            setOnClickListener {
                saveCurrentFormToProvider(prefs.selectedProvider)
                tvApiTestResult.visibility = View.VISIBLE
                tvApiTestResult.setTextColor(Color.parseColor("#38BDF8"))
                tvApiTestResult.text = "Saved ${prefs.selectedProvider.displayName} (${prefs.getModelId()})"
            }
        }

        val btnTest = Button(this).apply {
            text = "Test"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg("#059669", 10)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
            setOnClickListener {
                saveCurrentFormToProvider(prefs.selectedProvider)
                tvApiTestResult.visibility = View.VISIBLE
                tvApiTestResult.setTextColor(Color.parseColor("#FBBF24"))
                tvApiTestResult.text = "Testing..."
                uiScope.launch {
                    val res = aiEngine.testConnection()
                    tvApiTestResult.setTextColor(
                        if (res.success) Color.parseColor("#34D399") else Color.parseColor("#F87171")
                    )
                    tvApiTestResult.text = res.message
                }
            }
        }

        btnRow.addView(btnSave)
        btnRow.addView(btnTest)

        tvApiTestResult = TextView(this).apply {
            text = ""
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg("#1E293B", 8)
            visibility = View.GONE
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(10)
            layoutParams = lp
        }

        card.addView(cardTitle)
        card.addView(tabRow)
        card.addView(apiKeyLabel)
        card.addView(apiKeyRow)
        card.addView(modelLabel)
        card.addView(etModelId)
        card.addView(tvBaseUrlLabel)
        card.addView(etBaseUrl)
        card.addView(btnRow)
        card.addView(tvApiTestResult)

        return card
    }

    private fun makeFieldLabel(textStr: String): TextView {
        return TextView(this).apply {
            text = textStr
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(12), 0, dp(4))
        }
    }

    private fun makeEditText(hintStr: String): EditText {
        return EditText(this).apply {
            hint = hintStr
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = roundedBg("#1E293B", 10, "#334155", 1)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(44)
            )
        }
    }

    private fun loadSelectedProviderIntoForm(provider: LlmProvider) {
        for ((p, tabView) in providerButtons) {
            if (p == provider) {
                tabView.setTextColor(Color.WHITE)
                tabView.background = roundedBg("#4F46E5", 10)
            } else {
                tabView.setTextColor(Color.parseColor("#94A3B8"))
                tabView.background = roundedBg("#1E293B", 10)
            }
        }

        etApiKey.hint = "Key (${provider.keyHint})"
        etApiKey.setText(prefs.getApiKey(provider))
        etModelId.setText(prefs.getModelId(provider))
        etBaseUrl.setText(prefs.getBaseUrl(provider))

        val showUrl = provider == LlmProvider.CUSTOM
        tvBaseUrlLabel.visibility = if (showUrl) View.VISIBLE else View.GONE
        etBaseUrl.visibility = if (showUrl) View.VISIBLE else View.GONE
    }

    private fun saveCurrentFormToProvider(provider: LlmProvider) {
        prefs.setApiKey(provider, etApiKey.text.toString())
        prefs.setModelId(provider, etModelId.text.toString())
        prefs.setBaseUrl(provider, etBaseUrl.text.toString())
    }

    private fun refreshStates() {
        if (!prefs.onboardingComplete || !::permissionsContainer.isInitialized) return
        val hasOverlay = Settings.canDrawOverlays(this)
        val hasA11y = BolKarAccessibilityService.isServiceConnected()
        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasContacts = checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

        permissionsContainer.removeAllViews()
        if (hasOverlay && hasA11y && hasMic && hasContacts) {
            val readyText = TextView(this).apply {
                text = "Your assistance permissions are ready."
                setTextColor(Color.parseColor("#34D399"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                background = roundedBg("#064E3B", 10)
                setPadding(dp(12), dp(8), dp(12), dp(8))
            }
            permissionsContainer.addView(readyText)
        } else {
            if (!hasOverlay) {
                permissionsContainer.addView(
                    makeGrantButton("Show the floating button") {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    }
                )
            }
            if (!hasA11y) {
                permissionsContainer.addView(
                    makeGrantButton("Allow screen assistance") {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                )
            }
            if (!hasMic) permissionsContainer.addView(makeGrantButton("Allow microphone for voice commands") {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 202)
            })
            if (!hasContacts) permissionsContainer.addView(makeGrantButton("Allow contacts when calling or messaging") {
                requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 203)
            })
        }

        if (FloatingOrbService.isRunning) {
            tvSubtitle.text = "${connectionLabel()} · Say “Hey PIP” to begin."
            btnToggleOrb.text = "Pause hands-free listening"
            btnToggleOrb.background = roundedBg("#E5DAF4", 12)
        } else {
            tvSubtitle.text = "Ready when you are. Basic commands work without an AI key."
            btnToggleOrb.text = "Enable hands-free listening"
            btnToggleOrb.background = roundedBg("#E5DAF4", 12)
        }
        updateLanguageButton()
    }

    private fun updateLanguageButton() {
        if (!::btnLanguage.isInitialized) return
        btnLanguage.text = if (prefs.voiceLanguageCode.startsWith("hi")) "भाषा · हिन्दी" else "Language · English"
    }

    private fun connectionLabel(): String {
        val manager = getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork
        val online = network != null && manager.getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        return when {
            !online -> "Offline help"
            prefs.getApiKey().isBlank() -> "On-device help"
            else -> "AI connected"
        }
    }

    private fun makeGrantButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor("#FDE68A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = roundedBg("#422006", 10, "#B45309", 1)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(40)
            )
            lp.bottomMargin = dp(6)
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private fun toggleFloatingOrbService() {
        saveCurrentFormToProvider(prefs.selectedProvider)
        if (FloatingOrbService.isRunning) {
            prefs.alwaysOnWakeWord = false
            stopService(Intent(this, FloatingOrbService::class.java))
            btnToggleOrb.postDelayed({ refreshStates() }, 200)
        } else {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Grant Floating Overlay permission first", Toast.LENGTH_SHORT).show()
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
                return
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 202)
                return
            }
            prefs.alwaysOnWakeWord = true
            startFloatingOrb(autoStartVoice = false)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (!prefs.onboardingComplete) {
            if (requestCode == 202) prefs.onboardingStep = 2
            showSetup()
            return
        }
        if (requestCode == 202 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED &&
            Settings.canDrawOverlays(this) && !FloatingOrbService.isRunning) {
            prefs.alwaysOnWakeWord = true
            startFloatingOrb(autoStartVoice = false)
        }
        refreshStates()
    }

    private fun startFloatingOrb(autoStartVoice: Boolean) {
        val intent = Intent(this, FloatingOrbService::class.java).apply {
            if (autoStartVoice) action = FloatingOrbService.ACTION_START_VOICE_LOOP
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        btnToggleOrb.postDelayed({ refreshStates() }, 250)
    }
}
