package com.bolkar.copilot.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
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

    private val providerButtons = mutableMapOf<LlmProvider, TextView>()
    private lateinit var etApiKey: EditText
    private lateinit var etModelId: EditText
    private lateinit var tvBaseUrlLabel: TextView
    private lateinit var etBaseUrl: EditText
    private lateinit var tvApiTestResult: TextView
    private var isApiKeyVisible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AppPreferences(this)
        aiEngine = AiReasoningEngine(prefs)

        setContentView(buildMinimalDashboard())
        loadSelectedProviderIntoForm(prefs.selectedProvider)
        refreshStates()
    }

    override fun onResume() {
        super.onResume()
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
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0F19"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(24), dp(18), dp(28))
        }

        // --- CLEAN HEADER WITH BRAND LOGO ---
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }

        val logoView = ImageView(this).apply {
            setImageResource(R.drawable.bolkar_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                rightMargin = dp(12)
            }
        }

        val title = TextView(this).apply {
            text = "BolKar"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.DEFAULT_BOLD
        }

        headerRow.addView(logoView)
        headerRow.addView(title)

        tvSubtitle = TextView(this).apply {
            text = "Say \"Hey ${prefs.assistantName}\" or \"Hey BolKar\" anytime — zero taps"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(2), 0, dp(16))
        }

        // Primary Actions Row
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        btnToggleOrb = Button(this).apply {
            text = "Start Voice Co-Pilot"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg("#4F46E5", 12)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1.3f).apply {
                rightMargin = dp(10)
            }
            setOnClickListener { toggleFloatingOrbService() }
        }

        val btnTestForm = Button(this).apply {
            text = "Test Form"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg("#0D9488", 12)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
            setOnClickListener {
                saveCurrentFormToProvider(prefs.selectedProvider)
                if (Settings.canDrawOverlays(this@MainActivity)) {
                    startFloatingOrb(autoStartVoice = true)
                }
                startActivity(Intent(this@MainActivity, DemoSandboxActivity::class.java))
            }
        }

        actionsRow.addView(btnToggleOrb)
        actionsRow.addView(btnTestForm)

        // Dynamic Compact Permissions Container (only shows buttons for missing permissions)
        permissionsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(14)
            layoutParams = lp
        }

        root.addView(headerRow)
        root.addView(tvSubtitle)
        root.addView(actionsRow)
        root.addView(permissionsContainer)
        root.addView(buildWakeNameCard())
        root.addView(buildApiCard())

        scroll.addView(root)
        return scroll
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
            text = "✨ Wake Name (Like \"Hey Siri\")"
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
        val presets = listOf("Nova", "BolKar", "Jarvis")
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
        tvSubtitle.text = "Say \"Hey $clean\" or \"Hey BolKar\" anytime — zero taps"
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
            text = "LLM API"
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
        val hasOverlay = Settings.canDrawOverlays(this)
        val hasA11y = BolKarAccessibilityService.isServiceConnected()
        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasContacts = checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        val hasCall = checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val hasAnswerCalls = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        } else true
        val hasPhoneState = checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val hasSms = checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

        permissionsContainer.removeAllViews()
        if (hasOverlay && hasA11y && hasMic && hasContacts && hasCall && hasAnswerCalls && hasPhoneState && hasSms) {
            val readyText = TextView(this).apply {
                text = "✓ Always-On \"Hey ${prefs.assistantName}\" Active • Zero clicks needed"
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
                    makeGrantButton("Grant Floating Overlay Permission") {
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
                    makeGrantButton("Enable Accessibility Auto-Reader") {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                )
            }
            if (!hasMic || !hasContacts || !hasCall || !hasAnswerCalls || !hasPhoneState || !hasSms) {
                permissionsContainer.addView(
                    makeGrantButton("Allow Mic, Calls, Contacts & Phone State") {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            val perms = mutableListOf(
                                Manifest.permission.RECORD_AUDIO,
                                Manifest.permission.READ_CONTACTS,
                                Manifest.permission.CALL_PHONE,
                                Manifest.permission.READ_PHONE_STATE,
                                Manifest.permission.SEND_SMS
                            )
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                perms.add(Manifest.permission.ANSWER_PHONE_CALLS)
                            }
                            requestPermissions(perms.toTypedArray(), 201)
                        }
                    }
                )
            }
        }

        if (FloatingOrbService.isRunning) {
            btnToggleOrb.text = "Stop Co-Pilot"
            btnToggleOrb.background = roundedBg("#DC2626", 12)
        } else {
            btnToggleOrb.text = "Start Voice Co-Pilot"
            btnToggleOrb.background = roundedBg("#4F46E5", 12)
        }
    }

    private fun makeGrantButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = "⚠️ $label"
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
            prefs.alwaysOnWakeWord = true
            startFloatingOrb(autoStartVoice = false)
        }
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
