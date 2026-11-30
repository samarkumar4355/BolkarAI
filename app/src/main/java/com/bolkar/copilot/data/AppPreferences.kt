package com.bolkar.copilot.data

import android.content.Context
import android.content.SharedPreferences
import com.bolkar.copilot.model.UserProfileVault

enum class LlmProvider(
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val keyHint: String
) {
    GEMINI(
        displayName = "Google Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-3.5-flash-lite",
        keyHint = "AIzaSy... / AQ...."
    ),
    GROQ(
        displayName = "Groq (Ultra-Fast Voice)",
        defaultBaseUrl = "https://api.groq.com/openai/v1",
        defaultModel = "llama-3.3-70b-versatile",
        keyHint = "gsk_..."
    ),
    OPENAI(
        displayName = "OpenAI",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
        keyHint = "sk-..."
    ),
    CUSTOM(
        displayName = "Custom (OpenRouter / Sarvam / Local)",
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "google/gemini-2.0-flash-001",
        keyHint = "Bearer API Key..."
    )
}

class AppPreferences(context: Context) {
    private val secure = SecureStore(context)

    private val prefs: SharedPreferences =
        context.getSharedPreferences("bolkar_copilot_prefs", Context.MODE_PRIVATE)

    init {
        // AI credentials are now provisioned by the BolKar backend. Remove legacy
        // client-side keys and endpoints from upgraded installs so private screen
        // content cannot be sent directly to a provider by an old configuration.
        if (!prefs.getBoolean("client_ai_config_removed_v1", false)) {
            listOf("GEMINI", "GROQ", "OPENAI", "CUSTOM").forEach { provider ->
                secure.remove("api_key_$provider")
            }
            prefs.edit().apply {
                listOf("GEMINI", "GROQ", "OPENAI", "CUSTOM").forEach { provider ->
                    remove("api_key_$provider")
                    remove("model_id_$provider")
                    remove("base_url_$provider")
                }
                remove("selected_provider")
                putBoolean("client_ai_config_removed_v1", true)
            }.apply()
        }
    }

    var selectedProvider: LlmProvider
        get() {
            val raw = prefs.getString("selected_provider", LlmProvider.GEMINI.name)
            return try {
                LlmProvider.valueOf(raw ?: LlmProvider.GEMINI.name)
            } catch (_: Exception) {
                LlmProvider.GEMINI
            }
        }
        set(value) {
            prefs.edit().putString("selected_provider", value.name).apply()
        }

    fun getApiKey(provider: LlmProvider = selectedProvider): String {
        return secure.get("api_key_${provider.name}", prefs.getString("api_key_${provider.name}", "") ?: "").trim()
    }

    fun setApiKey(provider: LlmProvider, apiKey: String) {
        secure.put("api_key_${provider.name}", apiKey.trim())
    }

    fun getModelId(provider: LlmProvider = selectedProvider): String {
        val saved = prefs.getString("model_id_${provider.name}", "")?.trim() ?: ""
        if (provider == LlmProvider.GEMINI &&
            (saved == "gemini-2.0-flash" || saved == "gemini-2.5-flash" || saved == "gemini-3.8-flash")
        ) {
            return provider.defaultModel
        }
        return saved.ifBlank { provider.defaultModel }
    }

    fun setModelId(provider: LlmProvider, modelId: String) {
        prefs.edit().putString("model_id_${provider.name}", modelId.trim()).apply()
    }

    fun getBaseUrl(provider: LlmProvider = selectedProvider): String {
        val saved = prefs.getString("base_url_${provider.name}", "")?.trim() ?: ""
        return saved.ifBlank { provider.defaultBaseUrl }.trimEnd('/')
    }

    fun setBaseUrl(provider: LlmProvider, baseUrl: String) {
        prefs.edit().putString("base_url_${provider.name}", baseUrl.trim().trimEnd('/')).apply()
    }

    var useOfflineSmartFallback: Boolean
        get() = prefs.getBoolean("use_offline_smart_fallback", true)
        set(value) = prefs.edit().putBoolean("use_offline_smart_fallback", value).apply()

    var voiceLanguageCode: String
        get() = prefs.getString("voice_language_code", "en-IN") ?: "en-IN"
        set(value) = prefs.edit().putString("voice_language_code", value).apply()

    var onboardingComplete: Boolean
        get() = prefs.getBoolean("onboarding_complete", false)
        set(value) = prefs.edit().putBoolean("onboarding_complete", value).apply()

    var onboardingStep: Int
        get() = prefs.getInt("onboarding_step", 0).coerceIn(0, 4)
        set(value) = prefs.edit().putInt("onboarding_step", value.coerceIn(0, 4)).apply()

    var showConversationPanel: Boolean
        get() = prefs.getBoolean("show_conversation_panel", true)
        set(value) = prefs.edit().putBoolean("show_conversation_panel", value).apply()

    var hideOnSensitiveScreens: Boolean
        get() = prefs.getBoolean("hide_on_sensitive_screens", true)
        set(value) = prefs.edit().putBoolean("hide_on_sensitive_screens", value).apply()

    var orbPositionX: Int
        get() = prefs.getInt("orb_position_x", 16)
        set(value) = prefs.edit().putInt("orb_position_x", value).apply()

    var mascotSizeDp: Int
        get() = prefs.getInt("mascot_size_dp", 48).coerceIn(40, 72)
        set(value) = prefs.edit().putInt("mascot_size_dp", value.coerceIn(40, 72)).apply()

    var mascotDockEdge: String
        get() = prefs.getString("mascot_dock_edge", "auto") ?: "auto"
        set(value) = prefs.edit().putString("mascot_dock_edge", value).apply()

    var orbPositionY: Int
        get() = prefs.getInt("orb_position_y", 96)
        set(value) = prefs.edit().putInt("orb_position_y", value).apply()

    var preSubmitGuardrailEnabled: Boolean
        get() = prefs.getBoolean("pre_submit_guardrail", true)
        set(value) = prefs.edit().putBoolean("pre_submit_guardrail", value).apply()

    var assistantName: String
        get() = prefs.getString("assistant_name", "PIP")?.trim()?.ifBlank { "PIP" } ?: "PIP"
        set(value) = prefs.edit().putString("assistant_name", value.trim().ifBlank { "PIP" }).apply()

    var speechRate: Float
        get() = prefs.getFloat("speech_rate", 0.94f).coerceIn(0.78f, 1.12f)
        set(value) = prefs.edit().putFloat("speech_rate", value.coerceIn(0.78f, 1.12f)).apply()

    var hideMascotWhenIdle: Boolean
        get() = prefs.getBoolean("hide_mascot_when_idle", false)
        set(value) = prefs.edit().putBoolean("hide_mascot_when_idle", value).apply()

    var alwaysOnWakeWord: Boolean
        get() = prefs.getBoolean("always_on_wake_word", true)
        set(value) = prefs.edit().putBoolean("always_on_wake_word", value).apply()

    fun getProfileVault(): UserProfileVault {
        return UserProfileVault(
            fullName = secure.get("vault_full_name", prefs.getString("vault_full_name", "").orEmpty()),
            age = secure.get("vault_age", prefs.getString("vault_age", "").orEmpty()),
            gender = secure.get("vault_gender", prefs.getString("vault_gender", "").orEmpty()),
            phone = secure.get("vault_phone", prefs.getString("vault_phone", "").orEmpty()),
            email = secure.get("vault_email", prefs.getString("vault_email", "").orEmpty()),
            streetAddress = secure.get("vault_street", prefs.getString("vault_street", "").orEmpty()),
            landmark = secure.get("vault_landmark", prefs.getString("vault_landmark", "").orEmpty()),
            city = secure.get("vault_city", prefs.getString("vault_city", "").orEmpty()),
            pincode = secure.get("vault_pincode", prefs.getString("vault_pincode", "").orEmpty())
        )
    }

    fun saveProfileVault(vault: UserProfileVault) {
        secure.put("vault_full_name", vault.fullName.trim())
        secure.put("vault_age", vault.age.trim())
        secure.put("vault_gender", vault.gender.trim())
        secure.put("vault_phone", vault.phone.trim())
        secure.put("vault_email", vault.email.trim())
        secure.put("vault_street", vault.streetAddress.trim())
        secure.put("vault_landmark", vault.landmark.trim())
        secure.put("vault_city", vault.city.trim())
        secure.put("vault_pincode", vault.pincode.trim())
    }

    fun addTaskHistory(entry: String) {
        val current = secure.get("task_history", "").split("\n").filter { it.isNotBlank() }.toMutableSet()
        current.add("${System.currentTimeMillis()}|${entry.take(180)}")
        secure.put("task_history", current.toList().takeLast(30).joinToString("\n"))
    }

    fun getTaskHistory(): List<String> = secure.get("task_history", "").split("\n").filter { it.isNotBlank() }
        .sortedByDescending { it.substringBefore('|').toLongOrNull() ?: 0L }

    fun clearTaskHistory() = secure.remove("task_history")

    fun clearAllLocalData() {
        listOf(
            "task_history", "active_conversation_session",
            "api_key_GEMINI", "api_key_GROQ", "api_key_OPENAI", "api_key_CUSTOM",
            "vault_full_name", "vault_age", "vault_gender", "vault_phone", "vault_email",
            "vault_street", "vault_landmark", "vault_city", "vault_pincode"
        ).forEach(secure::remove)
        prefs.edit().clear().apply()
    }

    @Synchronized fun recordLatency(stage: String, durationMs: Long) {
        prefs.edit().putLong("latency_${stage}", durationMs).apply()
        val samples = prefs.getString("samples_$stage", "").orEmpty().split(',').mapNotNull { it.toLongOrNull() }
        prefs.edit().putString("samples_$stage", (samples + durationMs.coerceAtLeast(0)).takeLast(100).joinToString(",")).apply()
    }

    fun benchmarkReport(): String = listOf("mic_startup", "speech", "local", "screen", "ai_request", "action", "tts", "response_ready")
        .joinToString("\n") { stage ->
            val samples = prefs.getString("samples_$stage", "").orEmpty().split(',').mapNotNull { it.toLongOrNull() }.sorted()
            if (samples.isEmpty()) "$stage: no samples"
            else "$stage: n=${samples.size}, median=${samples[(samples.size - 1) / 2]}ms, p95=${samples[(kotlin.math.ceil(samples.size * .95).toInt() - 1).coerceAtLeast(0)]}ms"
        }

    fun clearBenchmarks() {
        val edit = prefs.edit()
        prefs.all.keys.filter { it.startsWith("samples_") || it.startsWith("latency_") }.forEach { edit.remove(it) }
        edit.apply()
    }

    fun latencySummary(): String = listOf("speech", "local", "ai_request", "action", "tts")
        .mapNotNull { stage ->
            val value = prefs.getLong("latency_${stage}", -1L)
            if (value >= 0) "${stage} ${value}ms" else null
        }.joinToString(" · ").ifBlank { "No timing samples yet" }
}
