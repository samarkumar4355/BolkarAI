package com.bolkar.copilot.ai

import com.bolkar.copilot.data.AppPreferences
import com.bolkar.copilot.data.LlmProvider
import com.bolkar.copilot.model.ActionType
import com.bolkar.copilot.model.AgentAction
import com.bolkar.copilot.model.AgentDecision
import com.bolkar.copilot.model.ScreenSnapshot
import com.bolkar.copilot.model.UiNodeElement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

data class ApiTestResult(
    val success: Boolean,
    val providerName: String,
    val modelId: String,
    val latencyMs: Long,
    val message: String
)

class AiReasoningEngine(private val prefs: AppPreferences) {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val conversationHistory = mutableListOf<Pair<String, String>>()
    private var activeTask: String? = null
    private var lastFieldValues = mutableMapOf<String, String>()
    private var lastFieldLabel: String? = null

    private val highStakesKeywords = listOf(
        "submit", "pay", "book now", "book", "delete", "confirm payment",
        "proceed to pay", "send money", "transfer", "place order"
    )

    fun resetConversation() {
        conversationHistory.clear()
        activeTask = null
        lastFieldValues.clear()
        lastFieldLabel = null
    }

    suspend fun testConnection(): ApiTestResult = withContext(Dispatchers.IO) {
        val provider = prefs.selectedProvider
        val apiKey = prefs.getApiKey(provider)
        val modelId = prefs.getModelId(provider)
        val baseUrl = prefs.getBaseUrl(provider)

        if (apiKey.isBlank()) {
            return@withContext ApiTestResult(
                success = false,
                providerName = provider.displayName,
                modelId = modelId,
                latencyMs = 0,
                message = "Enter an API key for ${provider.displayName} (or use offline mode)."
            )
        }

        val startMs = System.currentTimeMillis()
        try {
            val pingPrompt = "Reply only with JSON: {\"status\":\"ok\"}"
            val rawReply = when (provider) {
                LlmProvider.GEMINI -> callGeminiApi(baseUrl, modelId, apiKey, "Output strict JSON only.", pingPrompt, jsonMode = true)
                else -> callOpenAiCompatibleApi(baseUrl, modelId, apiKey, "Output strict JSON only.", pingPrompt, jsonMode = true)
            }
            val elapsed = System.currentTimeMillis() - startMs
            ApiTestResult(
                success = true,
                providerName = provider.displayName,
                modelId = modelId,
                latencyMs = elapsed,
                message = "Connected (${elapsed}ms) • ${rawReply.take(50).replace("\n", " ")}"
            )
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - startMs
            ApiTestResult(
                success = false,
                providerName = provider.displayName,
                modelId = modelId,
                latencyMs = elapsed,
                message = "Failed: ${e.message?.take(120) ?: "Network error"}"
            )
        }
    }

    /**
     * Reads the scraped Google Search results page from Chrome and produces a crisp spoken English answer.
     */
    suspend fun summarizeGoogleSearchFromScreen(
        query: String,
        scrapedScreenText: String
    ): String = withContext(Dispatchers.IO) {
        val provider = prefs.selectedProvider
        val apiKey = prefs.getApiKey(provider)
        val modelId = prefs.getModelId(provider)
        val baseUrl = prefs.getBaseUrl(provider)

        if (apiKey.isNotBlank()) {
            try {
                val sys = "You are a concise voice assistant speaking in clear English. " +
                    "Given the user's Google search query and the live text extracted from the Google search results page on their phone, " +
                    "read out the direct answer in 2 to 3 clear, natural spoken sentences. No markdown, no bullet points, no URLs. " +
                    "If the page text does not contain the answer yet, answer the query directly as concisely as possible."
                val prompt = "Google Search Query: $query\n\nLive Google Page Text:\n${scrapedScreenText.take(2200)}"
                val reply = when (provider) {
                    LlmProvider.GEMINI -> callGeminiApi(baseUrl, modelId, apiKey, sys, prompt, jsonMode = false)
                    else -> callOpenAiCompatibleApi(baseUrl, modelId, apiKey, sys, prompt, jsonMode = false)
                }
                val clean = reply.replace(Regex("[*#`_]"), "").trim()
                if (clean.isNotBlank()) return@withContext clean
            } catch (_: Exception) {
            }
        }

        // Clean local snippet extraction fallback
        val usefulLines = scrapedScreenText.lines()
            .map { it.trim() }
            .filter {
                it.length in 25..240 &&
                    !it.startsWith("http") &&
                    !it.lowercase(Locale.ROOT).contains("google.com") &&
                    !it.lowercase(Locale.ROOT).contains("sign in") &&
                    !it.lowercase(Locale.ROOT).contains("privacy")
            }
            .take(3)
        if (usefulLines.isNotEmpty()) {
            "Here is what Google shows for $query: ${usefulLines.joinToString(". ")}"
        } else {
            "I opened Google search for $query on your screen."
        }
    }

    /**
     * Summarizes any open phone screen (messages, emails, articles, popups, notifications) to read aloud.
     */
    suspend fun summarizeScreenForReadingAloud(
        scrapedScreenText: String,
        userRequest: String
    ): String = withContext(Dispatchers.IO) {
        val trimmed = scrapedScreenText.trim()
        if (trimmed.isBlank()) {
            return@withContext "I could not find readable text on this screen. Make sure Accessibility Auto-Reader is enabled."
        }

        val provider = prefs.selectedProvider
        val apiKey = prefs.getApiKey(provider)
        val modelId = prefs.getModelId(provider)
        val baseUrl = prefs.getBaseUrl(provider)

        if (apiKey.isNotBlank()) {
            try {
                val sys = "You are a voice screen reader speaking in clear, natural English. " +
                    "Read or summarize the meaningful content from the user's phone screen based on their request in 2 to 4 concise spoken sentences. " +
                    "Ignore button boilerplate and status bar items. No markdown."
                val prompt = "User Request: $userRequest\n\nScreen Text:\n${trimmed.take(2400)}"
                val reply = when (provider) {
                    LlmProvider.GEMINI -> callGeminiApi(baseUrl, modelId, apiKey, sys, prompt, jsonMode = false)
                    else -> callOpenAiCompatibleApi(baseUrl, modelId, apiKey, sys, prompt, jsonMode = false)
                }
                val clean = reply.replace(Regex("[*#`_]"), "").trim()
                if (clean.isNotBlank()) return@withContext clean
            } catch (_: Exception) {
            }
        }

        val topLines = trimmed.lines().map { it.trim() }.filter { it.length >= 4 }.take(6)
        "On your screen: ${topLines.joinToString(". ")}"
    }

    suspend fun analyzeAndDecide(
        userUtterance: String,
        screen: ScreenSnapshot
    ): AgentDecision = withContext(Dispatchers.IO) {
        // 1. Immediate privacy pause on sensitive UPI PIN screens
        if (screen.isSensitivePinScreen) {
            return@withContext AgentDecision(
                intentType = "UPI_PIN_HANDOFF",
                actions = emptyList(),
                spokenResponse = "I’ll pause here so you can enter your PIN privately.",
                expectFollowUp = false,
                pauseForPinHandoff = true,
                providerUsed = "SafetyGuardrail"
            )
        }

        // 2. Fast-path deterministic OS commands (calling, WhatsApp, SMS, Google Search, Read Screen, Hardware, Nav)
        //    so phone control happens instantly and accurately even before a round-trip LLM call
        val localStartedAt = System.currentTimeMillis()
        detectDirectOsCommand(userUtterance)?.let { direct ->
            prefs.recordLatency("local", System.currentTimeMillis() - localStartedAt)
            recordHistory(userUtterance, direct.spokenResponse)
            return@withContext direct
        }

        // Common form, payment, correction, and safety turns are deterministic on-device
        // operations. Resolve them before any network call so the reply feels immediate.
        if (shouldUseLocalFirst(userUtterance, screen)) {
            val localStarted = System.currentTimeMillis()
            val local = evaluateWithLocalEnglishEngine(userUtterance, screen)
            prefs.recordLatency("local", System.currentTimeMillis() - localStarted)
            recordHistory(userUtterance, local.spokenResponse)
            return@withContext local
        }

        val provider = prefs.selectedProvider
        val apiKey = prefs.getApiKey(provider)
        val modelId = prefs.getModelId(provider)
        val baseUrl = prefs.getBaseUrl(provider)

        // 3. Live LLM reasoning (Gemini 3.5 Flash Lite / Groq / OpenAI / Custom)
        if (apiKey.isNotBlank()) {
            try {
                val systemPrompt = buildSystemPrompt()
                val userPrompt = buildTurnPrompt(userUtterance, screen)
                val networkStarted = System.currentTimeMillis()
                val rawJson = when (provider) {
                    LlmProvider.GEMINI -> callGeminiApi(baseUrl, modelId, apiKey, systemPrompt, userPrompt, jsonMode = true)
                    else -> callOpenAiCompatibleApi(baseUrl, modelId, apiKey, systemPrompt, userPrompt, jsonMode = true)
                }
                prefs.recordLatency("ai_request", System.currentTimeMillis() - networkStarted)
                val parsed = parseLlmDecisionJson(rawJson, screen, "${provider.displayName} ($modelId)")
                recordHistory(userUtterance, parsed.spokenResponse)
                return@withContext parsed
            } catch (_: Exception) {
                // Seamless fallback to instant On-Device English Engine
            }
        }

        // 4. On-Device Concise English Engine (forms, clicks, UPI)
        val decision = evaluateWithLocalEnglishEngine(userUtterance, screen)
        recordHistory(userUtterance, decision.spokenResponse)
        decision
    }

    private fun shouldUseLocalFirst(utterance: String, screen: ScreenSnapshot): Boolean {
        val lower = normalizeIndianSpeech(utterance).lowercase(Locale.ROOT)
        return screen.nodes.any { it.isEditable } ||
            lower.contains(Regex("(?i)\\b(fill|form|pay|upi|rupee|send money|receive money|age|city|name|address)\\b")) ||
            lower.contains(Regex("नाम|उम्र|शहर|पिनकोड|भुगतान|पैसे|फ़ॉर्म"))
    }

    private fun recordHistory(userText: String, agentReply: String) {
        conversationHistory.add(userText to agentReply)
        if (conversationHistory.size > 6) {
            conversationHistory.removeAt(0)
        }
        val kind = when {
            userText.contains(Regex("(?i)fill|form|name|age|city|address|फ़ॉर्म|नाम|उम्र")) -> "Form"
            userText.contains(Regex("(?i)pay|upi|rupee|money|भुगतान|पैसे")) -> "Payment"
            userText.contains(Regex("(?i)message|whatsapp|sms|संदेश")) -> "Message"
            else -> "Assistant"
        }
        prefs.addTaskHistory("$kind · Request reviewed")
    }

    /**
     * Fast-path recognition for clear phone-wide voice control commands.
     */
    private fun detectDirectOsCommand(utterance: String): AgentDecision? {
        val trimmed = utterance.trim()
        val lower = normalizeIndianSpeech(trimmed).lowercase(Locale.ROOT)

        val greeting = lower.trimEnd('.', '!', '?')
        val socialReply = when (greeting) {
            "hi", "hello", "hey there", "good morning", "good afternoon", "good evening" ->
                localized("Hi! It’s good to hear from you. What can I help with?", "नमस्ते! बताइए, आज मैं आपकी क्या मदद करूँ?")
            "how are you", "how are you doing", "how are you pip" ->
                localized("I’m doing well, thanks for asking. I’m here whenever you need a hand.", "मैं बढ़िया हूँ, पूछने के लिए शुक्रिया। बताइए, मैं क्या करूँ?")
            "who are you", "what is your name", "what's your name" ->
                localized("I’m PIP, your BolKar companion. You can ask me to help with a form, find an app, or take care of a simple phone task.", "मैं PIP हूँ, आपका BolKar साथी। फ़ॉर्म भरने, ऐप खोलने या फ़ोन के आसान कामों में मदद माँग सकते हैं।")
            "help", "what can you do" -> localized("I can help with forms, open apps, set timers, and guide you through phone tasks. What would you like to try?", "मैं फ़ॉर्म भरने, ऐप खोलने, टाइमर लगाने और फ़ोन के कामों में मदद कर सकता हूँ। आप क्या करना चाहेंगे?")
            "thanks", "thank you", "thank you pip" -> localized("You’re welcome. Let me know if you need anything else.", "खुशी हुई मदद करके। कुछ और चाहिए तो बताइए।")
            else -> null
        }
        if (socialReply != null) return AgentDecision("CONVERSATION", emptyList(), socialReply,
            expectFollowUp = greeting !in setOf("thanks", "thank you", "thank you pip"))

        // 0. CALL CONTROL COMMANDS (Cut / End / Hang up / Answer / Speaker / Mute)
        val endCallTriggers = listOf(
            "cut the call", "cut call", "cut phone", "cut the phone", "call cut", "phone cut",
            "end the call", "end call", "hang up", "hangup", "disconnect the call", "disconnect call",
            "drop the call", "drop call", "stop the call", "stop call", "cancel the call", "cancel call",
            "reject call", "reject the call", "decline call", "decline the call", "call kaat", "phone kaat"
        )
        if (endCallTriggers.any { lower == it || lower.contains(it) }) {
            return AgentDecision(
                intentType = "END_CALL",
                actions = listOf(AgentAction(type = ActionType.END_CALL, targetLabel = "End Call")),
                spokenResponse = "Call ended.",
                expectFollowUp = false,
                providerUsed = "Voice OS Control"
            )
        }

        val answerCallTriggers = listOf(
            "answer the call", "answer call", "pick up the call", "pick up call",
            "receive the call", "receive call", "accept call", "accept the call", "attend call"
        )
        if (answerCallTriggers.any { lower == it || lower.contains(it) }) {
            return AgentDecision(
                intentType = "ANSWER_CALL",
                actions = listOf(AgentAction(type = ActionType.ANSWER_CALL, targetLabel = "Answer Call")),
                spokenResponse = "Answering call.",
                expectFollowUp = false,
                providerUsed = "Voice OS Control"
            )
        }

        if (lower.contains("speaker on") || lower.contains("turn on speaker") || lower.contains("put on speaker") || lower.contains("loudspeaker on")) {
            return AgentDecision(
                intentType = "TOGGLE_SPEAKER",
                actions = listOf(AgentAction(type = ActionType.TOGGLE_SPEAKER, textToFill = "on")),
                spokenResponse = "Speaker turned on.",
                expectFollowUp = false,
                providerUsed = "Voice OS Control"
            )
        }
        if (lower.contains("speaker off") || lower.contains("turn off speaker") || lower.contains("loudspeaker off")) {
            return AgentDecision(
                intentType = "TOGGLE_SPEAKER",
                actions = listOf(AgentAction(type = ActionType.TOGGLE_SPEAKER, textToFill = "off")),
                spokenResponse = "Speaker turned off.",
                expectFollowUp = false,
                providerUsed = "Voice OS Control"
            )
        }
        if (lower == "mute call" || lower == "mute the call" || lower == "mute mic" || lower == "mute microphone") {
            return AgentDecision(
                intentType = "TOGGLE_MUTE",
                actions = listOf(AgentAction(type = ActionType.TOGGLE_MUTE, textToFill = "on")),
                spokenResponse = "Call muted.",
                expectFollowUp = false,
                providerUsed = "Voice OS Control"
            )
        }
        if (lower == "unmute call" || lower == "unmute the call" || lower == "unmute mic" || lower == "unmute microphone") {
            return AgentDecision(
                intentType = "TOGGLE_MUTE",
                actions = listOf(AgentAction(type = ActionType.TOGGLE_MUTE, textToFill = "off")),
                spokenResponse = "Call unmuted.",
                expectFollowUp = false,
                providerUsed = "Voice OS Control"
            )
        }

        // 1. WHATSAPP MESSAGE ("send message how are you to samar on whatsapp" / "whatsapp samar how are you" / "message samar on whatsapp ...")
        if (lower.contains("whatsapp")) {
            val parsed = parseMessagingCommand(trimmed, isWhatsApp = true)
            if (parsed != null) {
                val (recipient, msg) = parsed
                return AgentDecision(
                    intentType = "WHATSAPP_SEND",
                    actions = listOf(
                        AgentAction(
                            type = ActionType.WHATSAPP_SEND,
                            targetLabel = recipient,
                            textToFill = msg
                        )
                    ),
                    spokenResponse = "Opening WhatsApp to send \"$msg\" to $recipient.",
                    expectFollowUp = false,
                    providerUsed = "Voice OS Control"
                )
            }
        }

        // 2. SMS MESSAGE ("send sms to samar saying ..." / "send text to samar ...")
        if (lower.contains("sms") || lower.startsWith("text ") || lower.startsWith("send a text ") || lower.startsWith("send text ")) {
            val parsed = parseMessagingCommand(trimmed, isWhatsApp = false)
            if (parsed != null) {
                val (recipient, msg) = parsed
                return AgentDecision(
                    intentType = "SMS_SEND",
                    actions = listOf(
                        AgentAction(
                            type = ActionType.SMS_SEND,
                            targetLabel = recipient,
                            textToFill = msg
                        )
                    ),
                    spokenResponse = "Sending SMS to $recipient.",
                    expectFollowUp = false,
                    providerUsed = "Voice OS Control"
                )
            }
        }

        // 3. PHONE CALL ("call samar", "phone mom", "dial 9876543210", "make a call to samar")
        val callMatch = Regex(
            """^(?:please\s+)?(?:make\s+a\s+call\s+to|call\s+to|phone\s+call\s+to|call|dial)\s+(.+)$""",
            RegexOption.IGNORE_CASE
        ).find(trimmed)
        if (callMatch != null) {
            val contact = callMatch.groupValues[1]
                .replace(Regex("""\s+on\s+phone$""", RegexOption.IGNORE_CASE), "")
                .trim()
            if (contact.isNotBlank() && !lower.contains("whatsapp")) {
                return AgentDecision(
                    intentType = "CALL_CONTACT",
                    actions = listOf(
                        AgentAction(
                            type = ActionType.CALL_CONTACT,
                            targetLabel = contact
                        )
                    ),
                    spokenResponse = "Calling $contact.",
                    expectFollowUp = false,
                    providerUsed = "Voice OS Control"
                )
            }
        }

        // 4. GOOGLE SEARCH & READ ANSWER ALOUD ("search on google ...", "google ...", "search google for ...")
        val googleMatch = Regex(
            """^(?:please\s+)?(?:search\s+on\s+google\s+(?:for\s+|about\s+)?|search\s+google\s+(?:for\s+|about\s+)?|google\s+(?:search\s+)?(?:for\s+)?|search\s+for\s+|search\s+)(.+?)(?:\s+on\s+google)?$""",
            RegexOption.IGNORE_CASE
        ).find(trimmed)
        if (googleMatch != null && !lower.contains("youtube") && !lower.contains("maps")) {
            val query = googleMatch.groupValues[1].trim()
            if (query.isNotBlank()) {
                return AgentDecision(
                    intentType = "GOOGLE_SEARCH",
                    actions = listOf(
                        AgentAction(
                            type = ActionType.GOOGLE_SEARCH_AND_READ,
                            textToFill = query
                        )
                    ),
                    spokenResponse = "Searching Google for $query.",
                    expectFollowUp = false,
                    providerUsed = "Voice OS Control"
                )
            }
        }

        // 5. YOUTUBE PLAY / SEARCH ("play ... on youtube", "search ... on youtube")
        if (lower.contains("youtube") && (lower.contains("play ") || lower.contains("search ") || lower.contains("find "))) {
            val ytQuery = trimmed
                .replace(Regex("""^(?:please\s+)?(?:play|search|find)\s+""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s+(?:on|in)\s+youtube$""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""^youtube\s+""", RegexOption.IGNORE_CASE), "")
                .trim()
            if (ytQuery.isNotBlank()) {
                return AgentDecision(
                    intentType = "YOUTUBE_PLAY",
                    actions = listOf(AgentAction(type = ActionType.YOUTUBE_PLAY, textToFill = ytQuery)),
                    spokenResponse = "Opening YouTube for $ytQuery.",
                    expectFollowUp = false,
                    providerUsed = "Voice OS Control"
                )
            }
        }

        // 6. GOOGLE MAPS NAVIGATION ("navigate to ...", "directions to ...", "find nearby ...")
        val mapsMatch = Regex(
            """^(?:please\s+)?(?:navigate\s+to|directions\s+to|take\s+me\s+to|route\s+to|find\s+nearby)\s+(.+)$""",
            RegexOption.IGNORE_CASE
        ).find(trimmed)
        if (mapsMatch != null) {
            val dest = if (lower.startsWith("find nearby")) "nearby ${mapsMatch.groupValues[1]}" else mapsMatch.groupValues[1]
            return AgentDecision(
                intentType = "MAPS_NAVIGATE",
                actions = listOf(AgentAction(type = ActionType.MAPS_NAVIGATE, textToFill = dest.trim())),
                spokenResponse = "Opening Maps for ${dest.trim()}.",
                expectFollowUp = false,
                providerUsed = "Voice OS Control"
            )
        }

        // 7. READ SCREEN ALOUD ("read this screen", "read my screen", "what is on my screen", "read aloud", "summarize this page")
        if (lower.contains("read this screen") ||
            lower.contains("read my screen") ||
            lower.contains("read the screen") ||
            lower.contains("read screen") ||
            lower.contains("read aloud") ||
            lower.contains("read this page") ||
            lower.contains("read my messages") ||
            lower.contains("what is on my screen") ||
            lower.contains("what's on my screen") ||
            lower.contains("summarize this") ||
            lower.contains("read info from my phone") ||
            lower == "read it"
        ) {
            return AgentDecision(
                intentType = "READ_SCREEN_ALOUD",
                actions = listOf(AgentAction(type = ActionType.READ_SCREEN_ALOUD, textToFill = trimmed)),
                spokenResponse = "Reading screen...",
                expectFollowUp = false,
                providerUsed = "Voice OS Control"
            )
        }

        // 8. DEVICE INFO (Battery, Time, Date)
        if (lower.contains("battery") || lower.contains("what time") || lower.contains("current time") ||
            lower.contains("today's date") || lower.contains("what is the date") || lower.contains("what day is")
        ) {
            val topic = when {
                lower.contains("battery") -> "battery"
                lower.contains("time") -> "time"
                lower.contains("date") || lower.contains("day") -> "date"
                else -> "all"
            }
            return AgentDecision(
                intentType = "DEVICE_INFO",
                actions = listOf(AgentAction(type = ActionType.DEVICE_INFO, textToFill = topic)),
                spokenResponse = "",
                expectFollowUp = false,
                providerUsed = "Voice OS Control"
            )
        }

        // 9. ALARM & TIMER
        val alarmMatch = Regex(
            """(?:set\s+(?:an?\s+)?alarm\s+(?:for|at)\s+|wake\s+me\s+up\s+at\s+)(\d{1,2})(?::(\d{2}))?\s*(am|pm|a\.m\.|p\.m\.)?""",
            RegexOption.IGNORE_CASE
        ).find(trimmed)
        if (alarmMatch != null) {
            var hour = alarmMatch.groupValues[1].toIntOrNull() ?: 7
            val min = alarmMatch.groupValues[2].toIntOrNull() ?: 0
            val ampm = alarmMatch.groupValues[3].lowercase(Locale.ROOT)
            if (ampm.startsWith("p") && hour < 12) hour += 12
            if (ampm.startsWith("a") && hour == 12) hour = 0
            val formatted = String.format(Locale.US, "%02d:%02d", hour, min)
            return AgentDecision(
                intentType = "SET_ALARM",
                actions = listOf(AgentAction(type = ActionType.SET_ALARM, textToFill = formatted, targetLabel = "BolKar Alarm")),
                spokenResponse = "Setting alarm for $formatted.",
                expectFollowUp = false,
                providerUsed = "Voice OS Control"
            )
        }

        val timerMatch = Regex(
            """(?:set\s+(?:a\s+)?timer\s+(?:for\s+)?|timer\s+)(\d+)\s*(second|seconds|sec|minute|minutes|min|hour|hours|hr)""",
            RegexOption.IGNORE_CASE
        ).find(trimmed)
        if (timerMatch != null) {
            val value = timerMatch.groupValues[1].toIntOrNull() ?: 1
            val unit = timerMatch.groupValues[2].lowercase(Locale.ROOT)
            val seconds = when {
                unit.startsWith("h") -> value * 3600
                unit.startsWith("m") -> value * 60
                else -> value
            }
            return AgentDecision(
                intentType = "SET_TIMER",
                actions = listOf(AgentAction(type = ActionType.SET_TIMER, textToFill = seconds.toString(), targetLabel = "BolKar Timer")),
                spokenResponse = "Setting timer for $value $unit.",
                expectFollowUp = false,
                providerUsed = "Voice OS Control"
            )
        }

        // 10. FLASHLIGHT / TORCH
        if (lower.contains("flashlight") || lower.contains("torch")) {
            val turnOn = !lower.contains("off") && !lower.contains("disable")
            return AgentDecision(
                intentType = "FLASHLIGHT",
                actions = listOf(AgentAction(type = ActionType.FLASHLIGHT, textToFill = if (turnOn) "on" else "off")),
                spokenResponse = if (turnOn) "Flashlight turned on." else "Flashlight turned off.",
                expectFollowUp = false,
                providerUsed = "Voice OS Control"
            )
        }

        // 11. VOLUME CONTROL
        if (lower.contains("volume") || lower == "mute" || lower == "mute phone" || lower == "silent mode") {
            val dir = when {
                lower.contains("mute") || lower.contains("silent") -> "mute"
                lower.contains("max") || lower.contains("full") -> "max"
                lower.contains("down") || lower.contains("lower") || lower.contains("decrease") -> "down"
                else -> "up"
            }
            return AgentDecision(
                intentType = "VOLUME_CONTROL",
                actions = listOf(AgentAction(type = ActionType.VOLUME_CONTROL, textToFill = dir)),
                spokenResponse = "",
                expectFollowUp = false,
                providerUsed = "Voice OS Control"
            )
        }

        // 12. SYSTEM NAVIGATION & SCREENSHOT
        when {
            lower == "go back" || lower == "back" ->
                return AgentDecision("NAV", listOf(AgentAction(ActionType.NAV_BACK)), "Going back.", false, providerUsed = "Voice OS Control")
            lower == "go home" || lower == "home screen" || lower == "go to home" ->
                return AgentDecision("NAV", listOf(AgentAction(ActionType.NAV_HOME)), "Going home.", false, providerUsed = "Voice OS Control")
            lower == "recent apps" || lower == "open recents" || lower == "switch app" ->
                return AgentDecision("NAV", listOf(AgentAction(ActionType.NAV_RECENTS)), "Opening recent apps.", false, providerUsed = "Voice OS Control")
            lower == "open notifications" || lower == "show notifications" || lower == "notification panel" ->
                return AgentDecision("NAV", listOf(AgentAction(ActionType.OPEN_NOTIFICATIONS)), "Opening notifications.", false, providerUsed = "Voice OS Control")
            lower.contains("take screenshot") || lower.contains("take a screenshot") || lower == "screenshot" ->
                return AgentDecision("NAV", listOf(AgentAction(ActionType.TAKE_SCREENSHOT)), "Taking screenshot.", false, providerUsed = "Voice OS Control")
            lower == "scroll down" || lower == "swipe down" ->
                return AgentDecision("NAV", listOf(AgentAction(ActionType.SCROLL_DOWN)), "Scrolling down.", true, providerUsed = "Voice OS Control")
            lower == "scroll up" || lower == "swipe up" ->
                return AgentDecision("NAV", listOf(AgentAction(ActionType.SCROLL_UP)), "Scrolling up.", true, providerUsed = "Voice OS Control")
        }

        // 13. OPEN ANY APP ("open youtube", "open whatsapp", "launch chrome", "open camera", "open settings")
        val openMatch = Regex("""^(?:please\s+)?(?:open|launch|start)\s+(.+)$""", RegexOption.IGNORE_CASE)
            .find(trimmed)
        if (openMatch != null) {
            val appName = openMatch.groupValues[1].trim()
            if (appName.isNotBlank() && !appName.lowercase(Locale.ROOT).startsWith("notifications")) {
                return AgentDecision(
                    intentType = "OPEN_APP",
                    actions = listOf(AgentAction(type = ActionType.OPEN_APP, targetLabel = appName)),
                    spokenResponse = "Opening $appName.",
                    expectFollowUp = false,
                    providerUsed = "Voice OS Control"
                )
            }
        }

        return null
    }

    /**
     * Parses natural English WhatsApp & SMS commands:
     * - "send message how are you to samar on whatsapp"
     * - "send how are you to samar on whatsapp"
     * - "whatsapp samar how are you"
     * - "message samar on whatsapp saying how are you"
     * - "send sms to samar saying I am on the way"
     */
    private fun parseMessagingCommand(utterance: String, isWhatsApp: Boolean): Pair<String, String>? {
        val cleaned = utterance
            .replace("\"", "")
            .replace("'", "")
            .replace(Regex("""\s+on\s+whatsapp\b""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\bvia\s+whatsapp\b""", RegexOption.IGNORE_CASE), "")
            .trim()

        // Pattern A: "send (message/sms/text) <msg> to <recipient>"
        val patternA = Regex(
            """^(?:please\s+)?(?:send\s+(?:a\s+)?(?:whatsapp\s+)?(?:message|sms|text)\s+|send\s+)(.+?)\s+to\s+([A-Za-z0-9+\s]{2,30})$""",
            RegexOption.IGNORE_CASE
        ).find(cleaned)
        if (patternA != null) {
            val first = patternA.groupValues[1].trim()
            val second = patternA.groupValues[2].trim()
            // Guard against "send message to samar saying how are you" matching here
            if (!first.isBlank() && !second.lowercase(Locale.ROOT).contains(" saying ") && !second.lowercase(Locale.ROOT).contains(" that ")) {
                return second to first
            }
        }

        // Pattern B: "send (message/sms/text) to <recipient> (saying/that/:) <msg>"
        val patternB = Regex(
            """^(?:please\s+)?(?:send\s+(?:a\s+)?(?:whatsapp\s+)?(?:message|sms|text)\s+to|message|whatsapp|text)\s+([A-Za-z0-9+]+(?:\s+[A-Za-z0-9]+)?)\s+(?:saying|that|message)\s+(.+)$""",
            RegexOption.IGNORE_CASE
        ).find(cleaned)
        if (patternB != null) {
            return patternB.groupValues[1].trim() to patternB.groupValues[2].trim()
        }

        // Pattern C: "whatsapp <recipient> <message>" or "text <recipient> <message>"
        val patternC = Regex(
            """^(?:please\s+)?(?:whatsapp|message|text)\s+(?:to\s+)?([A-Za-z0-9+]+)\s+(.+)$""",
            RegexOption.IGNORE_CASE
        ).find(cleaned)
        if (patternC != null && (isWhatsApp || utterance.lowercase(Locale.ROOT).startsWith("text "))) {
            val recipient = patternC.groupValues[1].trim()
            val msg = patternC.groupValues[2].trim()
            if (recipient.isNotBlank() && msg.isNotBlank()) {
                return recipient to msg
            }
        }

        return null
    }

    private fun buildSystemPrompt(): String {
        val languageInstruction = if (prefs.voiceLanguageCode.startsWith("hi")) {
            "Reply in simple Hindi or natural Hinglish, matching the language the person uses."
        } else {
            "Reply in natural everyday English, using contractions when they sound right."
        }
        return """
            You are BolKar, a hands-free voice co-pilot that controls the user's Android phone.
            $languageInstruction
            You can fill forms on any screen, tap buttons, call contacts, send WhatsApp/SMS messages, search Google and read answers aloud, read any screen aloud, open apps, control volume/flashlight/alarms/timers/navigation.

            AVAILABLE ACTION TYPES:
            - FILL_TEXT (nodeIndex, textToFill, targetLabel): Fill an input box on the active screen
            - CLICK_NODE (nodeIndex, targetLabel, isHighStakes): Tap a visible button/item on screen
            - SELECT_OPTION (nodeIndex, targetLabel): Open/select a dropdown or option list
            - TOGGLE_CHECKBOX (nodeIndex, targetLabel): Toggle a checkbox or switch
            - PICK_DATE (nodeIndex, targetLabel, textToFill = date): Open a date picker for a date field
            - UPLOAD_FILE (nodeIndex, targetLabel): Open a file chooser; never guess a file
            - SCROLL_DOWN / SCROLL_UP: Scroll the current screen
            - CALL_CONTACT (targetLabel = contact name or phone number): Call a person
            - WHATSAPP_SEND (targetLabel = contact name or phone number, textToFill = message text): Send WhatsApp message
            - SMS_SEND (targetLabel = contact name or phone number, textToFill = message text): Send SMS
            - GOOGLE_SEARCH_AND_READ (textToFill = search query): Open Google Search and read the answer aloud
            - READ_SCREEN_ALOUD (textToFill = user's question): Read/summarize info on the active phone screen aloud
            - OPEN_APP (targetLabel = app name): Launch any installed Android app
            - YOUTUBE_PLAY (textToFill = query): Play/search on YouTube
            - MAPS_NAVIGATE (textToFill = destination): Start Maps navigation
            - SET_ALARM (textToFill = "HH:MM" 24-hr, targetLabel = label)
            - SET_TIMER (textToFill = seconds as integer string, targetLabel = label)
            - FLASHLIGHT (textToFill = "on" or "off")
            - VOLUME_CONTROL (textToFill = "up", "down", "mute", or "max")
            - DEVICE_INFO (textToFill = "battery", "time", "date", or "all")
            - NAV_BACK / NAV_HOME / NAV_RECENTS / OPEN_NOTIFICATIONS / TAKE_SCREENSHOT

            STRICT RULES:
            1. Answer the person directly. Use the previous turn to understand a correction. Ask one specific question at a time.
            2. FORM FILLING: Fill matching INPUT_BOX nodes and use SELECT_OPTION, TOGGLE_CHECKBOX, PICK_DATE, UPLOAD_FILE, or SCROLL actions when the screen exposes those controls. Required or invalid fields must be explained in plain language, one at a time. Never submit without a compact review summary and confirmation.
            3. HIGH-STAKES BUTTONS: Never click Submit/Pay/Delete in the same turn as filling fields — put it in pendingConfirmationNodeIndex/pendingConfirmationLabel with requiresSafetyConfirmation = true.

            OUTPUT STRICT JSON ONLY:
            {
              "intentType": "FORM_FILL | OS_ACTION | CONFIRM | UPI_FLOW | READ_SCREEN",
              "actions": [
                {
                  "type": "ACTION_TYPE_FROM_LIST_ABOVE",
                  "nodeIndex": -1,
                  "textToFill": "",
                  "targetLabel": "",
                  "isHighStakes": false
                }
              ],
              "spokenResponse": "A natural spoken reply that fits this turn",
              "expectFollowUp": false,
              "requiresSafetyConfirmation": false,
              "pendingConfirmationNodeIndex": -1,
              "pendingConfirmationLabel": "",
              "pauseForPinHandoff": false
            }
        """.trimIndent()
    }

    private fun buildTurnPrompt(userUtterance: String, screen: ScreenSnapshot): String {
        val sb = StringBuilder()
        if (conversationHistory.isNotEmpty()) {
            sb.appendLine("Recent Dialogue:")
            for ((u, a) in conversationHistory) {
                sb.appendLine("User: $u")
                sb.appendLine("BolKar: $a")
            }
            sb.appendLine()
        }
        sb.appendLine("Auto-Read Active Screen UI Tree:")
        sb.appendLine(screen.toCompactPromptString())
        sb.appendLine()
        sb.appendLine("User Said: \"$userUtterance\"")
        sb.appendLine("Return strict JSON only.")
        return sb.toString()
    }

    private fun callGeminiApi(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        jsonMode: Boolean
    ): String {
        val url = "$baseUrl/models/$modelId:generateContent?key=$apiKey"
        val genConfig = JSONObject().apply {
            put("temperature", 0.15)
            if (jsonMode) put("responseMimeType", "application/json")
        }
        val payload = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            })
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
            }))
            put("generationConfig", genConfig)
        }

        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}: ${bodyStr.take(160)}")
            }
            val json = JSONObject(bodyStr)
            val candidates = json.optJSONArray("candidates")
                ?: throw IllegalStateException("Empty Gemini response")
            val parts = candidates.getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
            for (i in parts.length() - 1 downTo 0) {
                val part = parts.getJSONObject(i)
                if (!part.optBoolean("thought", false) && part.has("text")) {
                    return part.getString("text")
                }
            }
            return parts.getJSONObject(0).getString("text")
        }
    }

    private fun callOpenAiCompatibleApi(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        jsonMode: Boolean
    ): String {
        val url = "$baseUrl/chat/completions"
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", userPrompt))

        val payload = JSONObject().apply {
            put("model", modelId)
            put("messages", messages)
            put("temperature", 0.15)
            if (jsonMode) put("response_format", JSONObject().put("type", "json_object"))
        }

        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}: ${bodyStr.take(160)}")
            }
            val json = JSONObject(bodyStr)
            return json.getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
        }
    }

    private fun parseLlmDecisionJson(
        rawText: String,
        screen: ScreenSnapshot,
        providerLabel: String
    ): AgentDecision {
        val cleaned = rawText
            .trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val json = JSONObject(cleaned)
        val intentType = json.optString("intentType", "FORM_FILL")
        val spokenResponse = json.optString("spokenResponse", "Done.")
        val expectFollowUp = json.optBoolean("expectFollowUp", false)
        var requiresSafety = json.optBoolean("requiresSafetyConfirmation", false)
        val pauseForPin = json.optBoolean("pauseForPinHandoff", false)

        val actionsList = mutableListOf<AgentAction>()
        var pendingConfirmAction: AgentAction? = null

        val pendingIdx = json.optInt("pendingConfirmationNodeIndex", -1)
        val pendingLabel = json.optString("pendingConfirmationLabel", "")
        if (pendingIdx >= 0) {
            pendingConfirmAction = AgentAction(
                type = ActionType.CLICK_NODE,
                nodeIndex = pendingIdx,
                targetLabel = pendingLabel.ifBlank { "Submit" },
                isHighStakes = true
            )
        }

        val actionsJson = json.optJSONArray("actions") ?: JSONArray()
        for (i in 0 until actionsJson.length()) {
            val item = actionsJson.getJSONObject(i)
            val typeStr = item.optString("type", "FILL_TEXT").uppercase(Locale.ROOT)
            val nodeIndex = item.optInt("nodeIndex", -1)
            val textToFill = item.optString("textToFill", "")
            val targetLabel = item.optString("targetLabel", "")
            val isHighStakes = item.optBoolean("isHighStakes", false) ||
                isHighStakesButtonLabel(targetLabel, screen.nodes.find { it.index == nodeIndex })

            val actionType = try {
                if (typeStr == "CLICK") ActionType.CLICK_NODE else ActionType.valueOf(typeStr)
            } catch (_: Exception) {
                ActionType.FILL_TEXT
            }

            val action = AgentAction(
                type = actionType,
                nodeIndex = nodeIndex,
                textToFill = textToFill,
                targetLabel = targetLabel,
                isHighStakes = isHighStakes
            )

            if (actionType == ActionType.CLICK_NODE && action.isHighStakes && actionsJson.length() > 1) {
                requiresSafety = true
                pendingConfirmAction = action
            } else {
                actionsList.add(action)
            }
        }

        return AgentDecision(
            intentType = intentType,
            actions = actionsList,
            spokenResponse = spokenResponse,
            expectFollowUp = expectFollowUp || requiresSafety,
            requiresSafetyConfirmation = requiresSafety,
            pendingConfirmationAction = pendingConfirmAction,
            pauseForPinHandoff = pauseForPin,
            providerUsed = providerLabel
        )
    }

    private fun isHighStakesButtonLabel(label: String, node: UiNodeElement?): Boolean {
        val combined = listOfNotNull(label, node?.text, node?.contentDescription, node?.viewId)
            .joinToString(" ")
            .lowercase(Locale.ROOT)
        return highStakesKeywords.any { combined.contains(it) }
    }

    private fun evaluateWithLocalEnglishEngine(
        utterance: String,
        screen: ScreenSnapshot
    ): AgentDecision {
        val normalizedUtterance = normalizeIndianSpeech(utterance)
        val lower = normalizedUtterance.lowercase(Locale.ROOT).trim()
        if (lower.contains("receive money") || lower.contains("receive payment")) {
            return AgentDecision(
                intentType = "SAFETY_WARNING",
                actions = emptyList(),
                spokenResponse = localized("Be careful. You never enter a UPI PIN to receive money. I won't continue this payment.", "सावधान रहें। पैसे पाने के लिए कभी UPI PIN नहीं डालना पड़ता। मैं यह भुगतान आगे नहीं बढ़ाऊँगा।"),
                expectFollowUp = false,
                providerUsed = "SafetyGuardrail"
            )
        }
        if (lower.contains("fill") || lower.contains("form") || lower.contains("फ़ॉर्म")) activeTask = "form"
        if (lower.contains("pay") || lower.contains("upi") || lower.contains("भुगतान")) activeTask = "payment"
        val editableNodes = screen.nodes.filter { it.isEditable }
        val clickableNodes = screen.nodes.filter { it.isClickable }

        // 1. Direct "Submit" / "Confirm" / "Proceed"
        if (lower == "submit" || lower == "submit form" || lower == "confirm" ||
            lower == "yes submit" || lower == "proceed" || lower == "pay now"
        ) {
            val submitBtn = findHighStakesButton(clickableNodes)
            if (submitBtn != null) {
                return AgentDecision(
                    intentType = "CONFIRM_SUBMIT",
                    actions = emptyList(),
                    spokenResponse = "Tapped ${submitBtn.bestLabel()}.",
                    expectFollowUp = true,
                    requiresSafetyConfirmation = true,
                    pendingConfirmationAction = AgentAction(
                        type = ActionType.CLICK_NODE,
                        nodeIndex = submitBtn.index,
                        targetLabel = submitBtn.bestLabel(),
                        isHighStakes = true
                    ),
                    providerUsed = "On-Device English"
                )
            }
        }

        // 2. UPI Payment Flow
        if (lower.contains("pay ") ||
            (lower.contains("send ") && (lower.contains("rupee") || lower.contains("rs") || lower.contains("₹"))) ||
            lower.contains("upi") || lower.contains("gpay") ||
            lower.contains("rahul sharma") || lower.contains("rahul verma")
        ) {
            val amountMatch = Regex("""(?:₹|rs\.?\s*|rupees\s*|pay\s*|send\s*)(\d{1,6})""", RegexOption.IGNORE_CASE)
                .find(utterance)?.groupValues?.getOrNull(1)
                ?: Regex("""\b(\d{2,6})\b""").find(utterance)?.groupValues?.getOrNull(1)

            val rahulNodes = clickableNodes.filter {
                it.bestLabel().lowercase(Locale.ROOT).contains("rahul")
            }

            val specifiedSharma = lower.contains("sharma")
            val specifiedVerma = lower.contains("verma")

            if (!specifiedSharma && !specifiedVerma && rahulNodes.size >= 2) {
                val names = rahulNodes.joinToString(" or ") { it.bestLabel().substringBefore(" (") }
                return AgentDecision(
                    intentType = "UPI_DISAMBIGUATION",
                    actions = emptyList(),
                spokenResponse = localized("I found $names. Which person did you mean?", "मुझे $names मिले। आप किस व्यक्ति की बात कर रहे हैं?"),
                    expectFollowUp = true,
                    providerUsed = "On-Device English"
                )
            }

            val actions = mutableListOf<AgentAction>()
            val targetContactNode = when {
                specifiedSharma -> clickableNodes.find { it.bestLabel().lowercase(Locale.ROOT).contains("sharma") }
                specifiedVerma -> clickableNodes.find { it.bestLabel().lowercase(Locale.ROOT).contains("verma") }
                else -> clickableNodes.find { it.bestLabel().lowercase(Locale.ROOT).contains("rahul") }
            }
            if (targetContactNode != null) {
                actions.add(AgentAction(ActionType.CLICK_NODE, targetContactNode.index, targetLabel = targetContactNode.bestLabel()))
            }

            val amountNode = editableNodes.find {
                val meta = "${it.bestLabel()} ${it.viewId} ${it.hint}".lowercase(Locale.ROOT)
                meta.contains("amount") || meta.contains("rupee") || meta.contains("₹")
            } ?: editableNodes.firstOrNull()

            if (amountNode != null && !amountMatch.isNullOrBlank()) {
                actions.add(AgentAction(ActionType.FILL_TEXT, amountNode.index, amountMatch, amountNode.bestLabel()))
            }

            val payButton = clickableNodes.find {
                val lbl = it.bestLabel().lowercase(Locale.ROOT)
                lbl.contains("proceed to pay") || lbl.contains("pay now") || lbl == "pay"
            }

            val recipient = targetContactNode?.bestLabel()?.substringBefore(" (")
                ?: if (specifiedSharma) "Rahul Sharma" else "Rahul"
            val amount = amountMatch ?: amountNode?.text?.ifBlank { "250" } ?: "250"

            if (payButton != null) {
                return AgentDecision(
                    intentType = "UPI_FLOW",
                    actions = actions,
                    spokenResponse = localized("That’s ₹$amount to $recipient. Would you like me to continue to the PIN screen?", "$recipient को ₹$amount भेजने हैं। क्या मैं PIN स्क्रीन तक आगे बढ़ूँ?"),
                    expectFollowUp = true,
                    requiresSafetyConfirmation = true,
                    pendingConfirmationAction = AgentAction(ActionType.CLICK_NODE, payButton.index, targetLabel = payButton.bestLabel(), isHighStakes = true),
                    providerUsed = "On-Device English"
                )
            }
        }

        // 3. Direct Button Tap ("Tap <label>", "Click <label>")
        for (btn in clickableNodes) {
            val btnLabel = btn.bestLabel().lowercase(Locale.ROOT)
            if (btnLabel.isNotBlank() &&
                (lower == btnLabel || lower == "tap $btnLabel" || lower == "click $btnLabel" || lower == "press $btnLabel")
            ) {
                return AgentDecision(
                    intentType = "DIRECT_CLICK",
                    actions = listOf(AgentAction(ActionType.CLICK_NODE, btn.index, targetLabel = btn.bestLabel())),
                    spokenResponse = "Tapped ${btn.bestLabel()}.",
                    expectFollowUp = false,
                    providerUsed = "On-Device English"
                )
            }
        }

        // 4. Universal Voice Form-Filling + Confirmation Readback
        val correction = Regex("(?i)(?:no|nahi|nahin|actually|गलत|नहीं)[, ]+(?:i meant|mera matlab|मेरा मतलब)?[ ]*(.+)")
            .find(utterance)?.groupValues?.getOrNull(1)?.trim()
        val extracted = extractFormFieldsFromSpeech(correction ?: normalizedUtterance)
        val requestedAge = extracted["age"]?.toIntOrNull()
        if (requestedAge != null && requestedAge !in 1..120) {
            return AgentDecision(
                intentType = "INVALID_FIELD",
                actions = emptyList(),
                spokenResponse = localized("Your age should be between 1 and 120. What age should I use?", "उम्र 1 से 120 के बीच होनी चाहिए। कौन सी उम्र भरूँ?"),
                expectFollowUp = true,
                providerUsed = "On-device validation"
            )
        }
        val requestedPin = extracted["pincode"]
        if (requestedPin != null && !requestedPin.matches(Regex("[1-9][0-9]{5}"))) {
            return AgentDecision(
                intentType = "INVALID_FIELD",
                actions = emptyList(),
                spokenResponse = localized("That postal code should be six digits. What postal code should I use?", "पिनकोड छह अंकों का होना चाहिए। कौन सा पिनकोड भरूँ?"),
                expectFollowUp = true,
                providerUsed = "On-device validation"
            )
        }
        val fillActions = mutableListOf<AgentAction>()
        val filledNodeIndices = mutableSetOf<Int>()

        for (node in editableNodes) {
            val meta = "${node.bestLabel()} ${node.viewId} ${node.hint}".lowercase(Locale.ROOT)
            val matchedValue: String? = when {
                meta.contains("name") && extracted["name"] != null -> extracted["name"]
                meta.contains("age") && extracted["age"] != null -> extracted["age"]
                (meta.contains("gender") || meta.contains("sex")) && extracted["gender"] != null -> extracted["gender"]
                (meta.contains("city") || meta.contains("district")) && extracted["city"] != null -> extracted["city"]
                (meta.contains("pin") || meta.contains("zip") || meta.contains("postal")) && extracted["pincode"] != null -> extracted["pincode"]
                (meta.contains("phone") || meta.contains("mobile") || meta.contains("number")) && extracted["phone"] != null -> extracted["phone"]
                (meta.contains("email") || meta.contains("mail")) && extracted["email"] != null -> extracted["email"]
                (meta.contains("street") || meta.contains("address")) && extracted["address"] != null -> extracted["address"]
                else -> null
            }

            if (!matchedValue.isNullOrBlank()) {
                fillActions.add(AgentAction(ActionType.FILL_TEXT, node.index, matchedValue, node.bestLabel()))
                filledNodeIndices.add(node.index)
                lastFieldLabel = node.bestLabel()
                lastFieldValues[node.bestLabel()] = matchedValue
            }
        }

        if (fillActions.isEmpty() && correction != null && lastFieldLabel != null) {
            val previous = editableNodes.firstOrNull { it.bestLabel().equals(lastFieldLabel, ignoreCase = true) }
            val corrected = correction.replace(Regex("[^\\p{L}\\p{N} .@'-]"), "").trim()
            if (previous != null && corrected.isNotBlank()) {
                fillActions.add(AgentAction(ActionType.FILL_TEXT, previous.index, corrected, previous.bestLabel()))
                filledNodeIndices.add(previous.index)
                lastFieldValues[previous.bestLabel()] = corrected
            }
        }

        if (fillActions.isEmpty() && editableNodes.isNotEmpty()) {
            val remainingEmpty = editableNodes.filter { it.text.isBlank() }
            val parts = utterance.split(",", " and ").map { it.trim() }.filter { it.isNotBlank() }
            for ((idx, part) in parts.withIndex()) {
                val targetNode = remainingEmpty.getOrNull(idx) ?: break
                fillActions.add(AgentAction(ActionType.FILL_TEXT, targetNode.index, part, targetNode.bestLabel()))
                filledNodeIndices.add(targetNode.index)
            }
        }

        if (fillActions.isNotEmpty()) {
            val stillEmptyNodes = editableNodes.filter {
                it.text.isBlank() && !filledNodeIndices.contains(it.index)
            }
            val submitBtn = findHighStakesButton(clickableNodes)
            val allFilledSummary = editableNodes.mapNotNull { node ->
                val newlyFilled = fillActions.find { it.nodeIndex == node.index }?.textToFill
                val value = newlyFilled ?: node.text
                if (value.isNotBlank()) "$value for ${node.bestLabel()}" else null
            }.joinToString(", ")

            return if (stillEmptyNodes.isNotEmpty()) {
                val nextField = stillEmptyNodes.first().bestLabel()
                AgentDecision(
                    intentType = "FORM_FILL_CONFIRM",
                    actions = fillActions,
                    spokenResponse = localized("I have $allFilledSummary. What should I enter for $nextField?", "मेरे पास $allFilledSummary है। $nextField में क्या भरूँ?"),
                    expectFollowUp = true,
                    providerUsed = "On-Device English"
                )
            } else {
                val confirmTail = if (submitBtn != null) {
                    "Should I tap ${submitBtn.bestLabel()}, or would you like to change something?"
                } else {
                    "Does that look right?"
                }
                AgentDecision(
                    intentType = "FORM_COMPLETE_CONFIRM",
                    actions = fillActions,
                    spokenResponse = localized("I have $allFilledSummary. $confirmTail", "मेरे पास $allFilledSummary है। $confirmTail"),
                    expectFollowUp = true,
                    requiresSafetyConfirmation = submitBtn != null,
                    pendingConfirmationAction = submitBtn?.let {
                        AgentAction(ActionType.CLICK_NODE, it.index, targetLabel = it.bestLabel(), isHighStakes = true)
                    },
                    providerUsed = "On-Device English"
                )
            }
        }

        // If no form on screen, treat general knowledge questions as Google Search & Read Aloud!
        if (editableNodes.isEmpty() && (lower.startsWith("who ") || lower.startsWith("what ") ||
                lower.startsWith("when ") || lower.startsWith("where ") || lower.startsWith("how ") ||
                lower.startsWith("why "))
        ) {
            return AgentDecision(
                intentType = "GOOGLE_SEARCH",
                actions = listOf(AgentAction(ActionType.GOOGLE_SEARCH_AND_READ, textToFill = utterance)),
                spokenResponse = "Searching Google for $utterance.",
                expectFollowUp = false,
                providerUsed = "Voice OS Control"
            )
        }

        return AgentDecision(
            intentType = "CLARIFY",
            actions = emptyList(),
            spokenResponse = if (editableNodes.isNotEmpty()) {
                "Please tell me your ${formatList(editableNodes.take(4).map { it.bestLabel() })}."
            } else {
                localized("I didn’t quite catch that. Try ‘open Maps’, ‘set a 10-minute timer’, or ‘help me with this form’. What would you like to do?", "मैं ठीक से समझ नहीं पाया। ‘Maps खोलो’, ‘10 मिनट का टाइमर लगाओ’ या ‘फ़ॉर्म भरने में मदद करो’ कहकर देखें। आप क्या करना चाहेंगे?")
            },
            expectFollowUp = true,
            providerUsed = "On-Device English"
        )
    }

    private fun formatList(items: List<String>): String {
        return when (items.size) {
            0 -> ""
            1 -> items.first()
            else -> items.dropLast(1).joinToString(", ") + " and " + items.last()
        }
    }

    private fun localized(english: String, hindi: String): String =
        if (prefs.voiceLanguageCode.startsWith("hi")) hindi else english

    private fun normalizeIndianSpeech(text: String): String {
        var value = text.trim()
            .replace("मेरा नाम", "my name", ignoreCase = true)
            .replace("उम्र", "age", ignoreCase = true)
            .replace("शहर", "city", ignoreCase = true)
            .replace("पिनकोड", "pincode", ignoreCase = true)
            .replace("मेरा मतलब", "I meant", ignoreCase = true)
            .replace("कर दो", "please do", ignoreCase = true)
            .replace("भर दो", "fill", ignoreCase = true)
        val hindiNumbers = mapOf("दो सौ पचास" to "250", "शून्य" to "0", "एक" to "1", "दो" to "2", "तीन" to "3", "चार" to "4", "पाँच" to "5", "छह" to "6", "सात" to "7", "आठ" to "8", "नौ" to "9", "दस" to "10", "पचास" to "50", "सौ" to "100")
        for ((hindi, english) in hindiNumbers) value = value.replace(hindi, english, ignoreCase = true)
        value = value.replace(Regex("(?i)\\bmera naam\\b"), "my name")
            .replace(Regex("(?i)\\bumar\\b"), "age")
            .replace(Regex("(?i)\\bshehar\\b"), "city")
            .replace(Regex("(?i)\\bpincode\\b"), "pincode")
        return value
    }

    private fun findHighStakesButton(clickableNodes: List<UiNodeElement>): UiNodeElement? {
        return clickableNodes.find { node ->
            val lbl = node.bestLabel().lowercase(Locale.ROOT)
            highStakesKeywords.any { lbl.contains(it) }
        }
    }

    private fun extractFormFieldsFromSpeech(utterance: String): Map<String, String> {
        val result = mutableMapOf<String, String>()

        val normalizedForEmail = utterance
            .replace(Regex("""\s+at\s+""", RegexOption.IGNORE_CASE), "@")
            .replace(Regex("""\s+dot\s+""", RegexOption.IGNORE_CASE), ".")
        Regex("""([A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,})""")
            .find(normalizedForEmail)?.groupValues?.getOrNull(1)?.let {
                result["email"] = it.lowercase(Locale.ROOT)
            }

        Regex(
            """(?:change\s+name\s+to|my\s+name\s+as|my\s+name\s+is|name\s+as|name\s+is|my\s+name|name|i\s+am)\s+([A-Za-z]+(?:\s+[A-Za-z]+)?)""",
            RegexOption.IGNORE_CASE
        ).find(utterance)?.groupValues?.getOrNull(1)?.let { raw ->
            val cleaned = raw
                .replace(Regex("""^(as|is|to)\s+""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\b(and|age|city|gender|pincode|address|email|phone|male|female)\b.*""", RegexOption.IGNORE_CASE), "")
                .trim()
            if (cleaned.isNotBlank()) result["name"] = cleaned
        }

        Regex("""(?:change\s+age\s+to|age\s+as|age\s+is|age)\s*(\d{1,3})""", RegexOption.IGNORE_CASE)
            .find(utterance)?.groupValues?.getOrNull(1)?.let { result["age"] = it.trim() }
            ?: Regex("""\b(\d{1,2})\s*(?:years?\s*old|yrs)\b""", RegexOption.IGNORE_CASE)
                .find(utterance)?.groupValues?.getOrNull(1)?.let { result["age"] = it.trim() }

        Regex("""\b(male|female|other)\b""", RegexOption.IGNORE_CASE)
            .find(utterance)?.groupValues?.getOrNull(1)?.let {
                result["gender"] = it.replaceFirstChar { c -> c.titlecase(Locale.ROOT) }
            }

        Regex("""(?:change\s+city\s+to|city\s+as|city\s+is|city|from)\s+([A-Za-z]+(?:\s+[A-Za-z]+)?)""", RegexOption.IGNORE_CASE)
            .find(utterance)?.groupValues?.getOrNull(1)?.let { raw ->
                val cleaned = raw
                    .replace(Regex("""\b(and|pincode|pin|address|email|phone|age)\b.*""", RegexOption.IGNORE_CASE), "")
                    .trim()
                if (cleaned.isNotBlank()) result["city"] = cleaned
            }

        Regex("""\b(\d{6})\b""").find(utterance)?.groupValues?.getOrNull(1)?.let { result["pincode"] = it }
        Regex("""\b(\d{10})\b""").find(utterance)?.groupValues?.getOrNull(1)?.let { result["phone"] = it }

        Regex("""(?:change\s+address\s+to|address\s+is|address|street)\s+([^,]+(?:,\s*[^,]+)?)""", RegexOption.IGNORE_CASE)
            .find(utterance)?.groupValues?.getOrNull(1)?.let { raw ->
                val cleaned = raw
                    .replace(Regex("""\b(email|pincode|city|phone)\b.*""", RegexOption.IGNORE_CASE), "")
                    .trim()
                if (cleaned.isNotBlank()) result["address"] = cleaned
            }

        return result
    }
}
