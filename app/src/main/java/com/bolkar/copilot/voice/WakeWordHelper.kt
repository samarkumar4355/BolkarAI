package com.bolkar.copilot.voice

import java.util.Locale

data class WakeWordMatch(
    val matched: Boolean,
    val command: String = "",
    val matchedTranscript: String = ""
)

object WakeWordHelper {

    private val GREETING_PREFIXES = listOf("hey", "ok", "okay", "hi", "hello", "yo", "hay", "he", "aye", "a", "o")

    // Exact en-IN Google SpeechRecognizer transcriptions observed for "Hey Nova" / "Nova"
    private val NOVA_MERGED_WAKE_WORDS = listOf(
        "hinova",
        "hinva",
        "hinawa",
        "henova",
        "heova",
        "heyova",
        "lenovo",
        "innova",
        "hanova",
        "haynova",
        "anova",
        "inova",
        "enova",
        "hey know",
        "hey know a",
        "hey know about",
        "hey noba",
        "hey nov",
        "hey nova",
        "hi nova",
        "he nova",
        "hay nova",
        "ok nova",
        "okay nova",
        "hello nova",
        "nova",
        "noha",
        "nowa",
        "nava",
        "noah",
        "noba",
        "novah"
    )

    // Common en-IN / en-US SpeechRecognizer phonetic variants for "BolKar"
    private val BOLKAR_PHONETIC_VARIANTS = listOf(
        "bolkar",
        "bol kar",
        "bol car",
        "ball car",
        "bowl car",
        "balkar",
        "bulkar",
        "bholkar",
        "bal car",
        "bull car",
        "bolker",
        "bolgar",
        "ballkar",
        "bowlkar",
        "volcar",
        "heybolkar",
        "hibolkar"
    )

    // Only match looser sounds when explicitly preceded by a greeting like "hey" / "ok"
    private val GREETING_ONLY_BOLKAR_VARIANTS = listOf(
        "broker",
        "walker",
        "polka",
        "boulder",
        "vulgar",
        "worker",
        "bunker"
    )

    /**
     * Checks ALL recognition hypotheses returned by Android SpeechRecognizer.
     * Picks the best match (preferring one that also contains a command if present).
     */
    fun matchAnyHypothesis(hypotheses: List<String>, customName: String): WakeWordMatch {
        var wakeOnlyMatch: WakeWordMatch? = null
        for (raw in hypotheses) {
            val res = matchSingle(raw, customName)
            if (res.matched) {
                if (res.command.isNotBlank()) {
                    return res
                }
                if (wakeOnlyMatch == null) {
                    wakeOnlyMatch = res
                }
            }
        }
        return wakeOnlyMatch ?: WakeWordMatch(matched = false)
    }

    fun matchSingle(input: String, customName: String): WakeWordMatch {
        val trimmed = input.trim()
        if (trimmed.isBlank()) return WakeWordMatch(false)

        val normalized = trimmed
            .lowercase(Locale.ROOT)
            .replace(Regex("[,.!?;:]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        val customLower = customName.trim().lowercase(Locale.ROOT)

        // PIP works on upgraded installations too. Require the greeting to avoid
        // waking from ordinary words containing "pip" (e.g. pipeline).
        val pip = Regex("^(?:hey|hi|hello|okay|ok|हे|हाय)\\s+(?:pip|p i p|पिप|पीप)(?:\\s+(.*))?$")
            .matchEntire(normalized)
        if (pip != null) return WakeWordMatch(true, cleanLeadingFillers(pip.groupValues[1]), trimmed)
        if (customLower == "pip") return WakeWordMatch(false)

        val allPatterns = mutableListOf<String>()

        // Custom name + greetings + glued forms ("hey<name>", "hi<name>")
        if (customLower.isNotBlank()) {
            allPatterns.add(customLower)
            allPatterns.add("hey$customLower")
            allPatterns.add("hi$customLower")
            for (prefix in GREETING_PREFIXES) {
                allPatterns.add("$prefix $customLower")
            }
        }

        // Always include Nova & its real en-IN STT merged variants when Nova is default or selected
        if (customLower == "nova" || customLower.isBlank()) {
            allPatterns.addAll(NOVA_MERGED_WAKE_WORDS)
            for (prefix in GREETING_PREFIXES) {
                allPatterns.add("$prefix nova")
                allPatterns.add("$prefix noha")
                allPatterns.add("$prefix nowa")
                allPatterns.add("$prefix noba")
                allPatterns.add("$prefix nov")
                allPatterns.add("$prefix noah")
            }
        } else {
            // Even with a custom name, keep "hey nova" as fallback alias
            allPatterns.add("hey nova")
            allPatterns.add("hinova")
            allPatterns.add("henova")
        }

        // Always include BolKar & phonetic variants
        for (target in BOLKAR_PHONETIC_VARIANTS) {
            for (prefix in GREETING_PREFIXES) {
                allPatterns.add("$prefix $target")
            }
            allPatterns.add(target)
        }
        for (loose in GREETING_ONLY_BOLKAR_VARIANTS) {
            for (prefix in GREETING_PREFIXES) {
                allPatterns.add("$prefix $loose")
            }
        }
        allPatterns.add("hey siri")

        // Sort descending by length so longer phrases ("hey know about", "hey bol kar") strip cleanly
        val sortedPatterns = allPatterns.distinct().sortedByDescending { it.length }

        for (pattern in sortedPatterns) {
            if (normalized == pattern) {
                return WakeWordMatch(matched = true, command = "", matchedTranscript = trimmed)
            }
            if (normalized.startsWith("$pattern ")) {
                val cmd = normalized.substring(pattern.length).trim()
                return WakeWordMatch(matched = true, command = cleanLeadingFillers(cmd), matchedTranscript = trimmed)
            }
            val midIdx = normalized.indexOf(" $pattern ")
            if (midIdx >= 0) {
                val cmd = normalized.substring(midIdx + pattern.length + 2).trim()
                return WakeWordMatch(matched = true, command = cleanLeadingFillers(cmd), matchedTranscript = trimmed)
            }
            if (normalized.endsWith(" $pattern")) {
                return WakeWordMatch(matched = true, command = "", matchedTranscript = trimmed)
            }
        }

        // Fuzzy Levenshtein match on custom name (handles slight STT misspellings like "hey jarves" or "hey bolker")
        if (customLower.length >= 4 && !customLower.contains(" ")) {
            val words = normalized.split(" ")
            val maxDist = if (customLower.length >= 6) 2 else 1
            for (i in words.indices) {
                val w = words[i]
                if (w.length >= 3 && levenshtein(w, customLower) <= maxDist) {
                    val hasGreetingBefore = i > 0 && words[i - 1] in GREETING_PREFIXES
                    if (i == 0 || hasGreetingBefore) {
                        val remaining = words.drop(i + 1).joinToString(" ").trim()
                        return WakeWordMatch(
                            matched = true,
                            command = cleanLeadingFillers(remaining),
                            matchedTranscript = trimmed
                        )
                    }
                }
            }
        }

        return WakeWordMatch(false)
    }

    private fun cleanLeadingFillers(cmd: String): String {
        var res = cmd.trim()
        val fillers = listOf("please ", "can you ", "could you ", "just ", "tell me ", "kindly ")
        var changed = true
        while (changed) {
            changed = false
            for (f in fillers) {
                if (res.startsWith(f)) {
                    res = res.substring(f.length).trim()
                    changed = true
                }
            }
        }
        return res
    }

    private fun levenshtein(a: String, b: String): Int {
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) dp[i][0] = i
        for (j in 0..b.length) dp[0][j] = j
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[i][j] = minOf(
                    dp[i - 1][j] + 1,
                    dp[i][j - 1] + 1,
                    dp[i - 1][j - 1] + cost
                )
            }
        }
        return dp[a.length][b.length]
    }
}
