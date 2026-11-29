package com.bolkar.copilot.model

data class UiNodeElement(
    val index: Int,
    val viewId: String,
    val className: String,
    val text: String,
    val hint: String,
    val contentDescription: String,
    val nearbyLabel: String,
    val isEditable: Boolean,
    val isClickable: Boolean,
    val isCheckable: Boolean,
    val isChecked: Boolean,
    val isPassword: Boolean,
    val bounds: String,
    val isRequired: Boolean = false
) {
    fun bestLabel(): String {
        return when {
            hint.isNotBlank() -> hint
            nearbyLabel.isNotBlank() -> nearbyLabel
            contentDescription.isNotBlank() -> contentDescription
            text.isNotBlank() -> text
            viewId.isNotBlank() -> viewId.substringAfterLast("/")
            else -> "Element #$index"
        }
    }
}

data class ScreenSnapshot(
    val packageName: String,
    val activityName: String,
    val isSensitivePinScreen: Boolean,
    val sensitiveReason: String,
    val nodes: List<UiNodeElement>,
    val timestampMs: Long = System.currentTimeMillis()
) {
    fun signature(): String = buildString {
        append(packageName).append('|').append(activityName).append('|')
        nodes.filter { it.isEditable || it.isClickable || it.text.isNotBlank() }
            .take(80).forEach { append(it.index).append(':').append(it.bestLabel()).append(':').append(it.text).append(';') }
    }.hashCode().toUInt().toString(16)
    fun toCompactPromptString(): String {
        val sb = StringBuilder()
        sb.appendLine("Active App Package: $packageName")
        if (activityName.isNotBlank()) {
            sb.appendLine("Screen/Activity: $activityName")
        }
        if (isSensitivePinScreen) {
            sb.appendLine("WARNING: SENSITIVE_UPI_OR_PIN_SCREEN = true ($sensitiveReason)")
        }
        sb.appendLine("Visible UI Nodes (${nodes.size} total):")
        for (node in nodes) {
            val roles = mutableListOf<String>()
            if (node.isEditable) roles.add("INPUT_BOX")
            if (node.isClickable) roles.add("BUTTON/CLICKABLE")
            if (node.isCheckable) roles.add(if (node.isChecked) "CHECKED_BOX" else "UNCHECKED_BOX")
            if (node.className.contains("Spinner", true) || node.className.contains("Dropdown", true)) roles.add("DROPDOWN")
            if (node.className.contains("Radio", true)) roles.add("RADIO_OPTION")
            if (node.className.contains("Date", true)) roles.add("DATE_PICKER")
            if (node.isRequired) roles.add("REQUIRED")
            if (roles.isEmpty()) roles.add("TEXT_LABEL")

            val idPart = if (node.viewId.isNotBlank()) " id='${node.viewId.substringAfterLast("/")}'" else ""
            val labelPart = if (node.nearbyLabel.isNotBlank()) " label='${node.nearbyLabel}'" else ""
            val hintPart = if (node.hint.isNotBlank()) " hint='${node.hint}'" else ""
            val textPart = if (node.text.isNotBlank()) " currentText='${node.text}'" else ""
            val descPart = if (node.contentDescription.isNotBlank()) " desc='${node.contentDescription}'" else ""

            sb.appendLine("[#${node.index}] ${roles.joinToString(",")}$idPart$labelPart$hintPart$textPart$descPart")
        }
        return sb.toString()
    }
}

enum class ActionType {
    // On-screen form & UI actions
    FILL_TEXT,
    CLICK_NODE,
    SELECT_OPTION,
    TOGGLE_CHECKBOX,
    PICK_DATE,
    UPLOAD_FILE,
    SCROLL_DOWN,
    SCROLL_UP,

    // Full Phone Voice Control Actions
    CALL_CONTACT,
    END_CALL,
    ANSWER_CALL,
    TOGGLE_SPEAKER,
    TOGGLE_MUTE,
    WHATSAPP_SEND,
    SMS_SEND,
    GOOGLE_SEARCH_AND_READ,
    READ_SCREEN_ALOUD,
    OPEN_APP,
    YOUTUBE_PLAY,
    MAPS_NAVIGATE,
    SET_ALARM,
    SET_TIMER,
    FLASHLIGHT,
    VOLUME_CONTROL,
    DEVICE_INFO,
    NAV_BACK,
    NAV_HOME,
    NAV_RECENTS,
    OPEN_NOTIFICATIONS,
    TAKE_SCREENSHOT
}

data class AgentAction(
    val type: ActionType,
    val nodeIndex: Int = -1,
    val textToFill: String = "",
    val targetLabel: String = "",
    val isHighStakes: Boolean = false
)

data class AgentDecision(
    val intentType: String,
    val actions: List<AgentAction>,
    val spokenResponse: String,
    val expectFollowUp: Boolean = false,
    val requiresSafetyConfirmation: Boolean = false,
    val pendingConfirmationAction: AgentAction? = null,
    val pauseForPinHandoff: Boolean = false,
    val providerUsed: String = ""
)

data class UserProfileVault(
    val fullName: String,
    val age: String,
    val gender: String,
    val phone: String,
    val email: String,
    val streetAddress: String,
    val landmark: String,
    val city: String,
    val pincode: String
) {
    fun toPromptSummary(): String {
        return """
            Saved Profile:
            - Full Name: $fullName, Age: $age, Gender: $gender
            - Phone: $phone, Email: $email
            - Address: $streetAddress, $city, $pincode
        """.trimIndent()
    }
}
