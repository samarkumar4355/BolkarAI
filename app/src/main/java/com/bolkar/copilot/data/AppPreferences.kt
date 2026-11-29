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

    private val prefs: SharedPreferences =
        context.getSharedPreferences("bolkar_copilot_prefs", Context.MODE_PRIVATE)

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
        return prefs.getString("api_key_${provider.name}", "")?.trim() ?: ""
    }

    fun setApiKey(provider: LlmProvider, apiKey: String) {
        prefs.edit().putString("api_key_${provider.name}", apiKey.trim()).apply()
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

    var showConversationPanel: Boolean
        get() = prefs.getBoolean("show_conversation_panel", true)
        set(value) = prefs.edit().putBoolean("show_conversation_panel", value).apply()

    var preSubmitGuardrailEnabled: Boolean
        get() = prefs.getBoolean("pre_submit_guardrail", true)
        set(value) = prefs.edit().putBoolean("pre_submit_guardrail", value).apply()

    var assistantName: String
        get() = prefs.getString("assistant_name", "Nova")?.trim()?.ifBlank { "Nova" } ?: "Nova"
        set(value) = prefs.edit().putString("assistant_name", value.trim().ifBlank { "Nova" }).apply()

    var alwaysOnWakeWord: Boolean
        get() = prefs.getBoolean("always_on_wake_word", true)
        set(value) = prefs.edit().putBoolean("always_on_wake_word", value).apply()

    fun getProfileVault(): UserProfileVault {
        return UserProfileVault(
            fullName = prefs.getString("vault_full_name", "Aarav Sharma") ?: "Aarav Sharma",
            age = prefs.getString("vault_age", "28") ?: "28",
            gender = prefs.getString("vault_gender", "Male") ?: "Male",
            phone = prefs.getString("vault_phone", "9876543210") ?: "9876543210",
            email = prefs.getString("vault_email", "aarav.sharma@gmail.com") ?: "aarav.sharma@gmail.com",
            streetAddress = prefs.getString("vault_street", "House 42, Indirapuram, Sector 12")
                ?: "House 42, Indirapuram, Sector 12",
            landmark = prefs.getString("vault_landmark", "Near Shipra Mall") ?: "Near Shipra Mall",
            city = prefs.getString("vault_city", "Ghaziabad") ?: "Ghaziabad",
            pincode = prefs.getString("vault_pincode", "201014") ?: "201014"
        )
    }

    fun saveProfileVault(vault: UserProfileVault) {
        prefs.edit()
            .putString("vault_full_name", vault.fullName.trim())
            .putString("vault_age", vault.age.trim())
            .putString("vault_gender", vault.gender.trim())
            .putString("vault_phone", vault.phone.trim())
            .putString("vault_email", vault.email.trim())
            .putString("vault_street", vault.streetAddress.trim())
            .putString("vault_landmark", vault.landmark.trim())
            .putString("vault_city", vault.city.trim())
            .putString("vault_pincode", vault.pincode.trim())
            .apply()
    }

    fun addTaskHistory(entry: String) {
        val current = prefs.getStringSet("task_history", emptySet()).orEmpty().toMutableSet()
        current.add("${System.currentTimeMillis()}|${entry.take(180)}")
        prefs.edit().putStringSet("task_history", current.toList().takeLast(30).toSet()).apply()
    }

    fun getTaskHistory(): List<String> = prefs.getStringSet("task_history", emptySet()).orEmpty()
        .sortedByDescending { it.substringBefore('|').toLongOrNull() ?: 0L }

    fun clearTaskHistory() = prefs.edit().remove("task_history").apply()
}
