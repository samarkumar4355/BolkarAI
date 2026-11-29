package com.bolkar.copilot.model

data class ConversationSession(
    val taskType: String = "",
    val packageName: String = "",
    val contactName: String = "",
    val formFields: Map<String, String> = emptyMap(),
    val lastQuestion: String = "",
    val lastAction: String = "",
    val pendingConfirmation: String = "",
    val screenSignature: String = "",
    val updatedAt: Long = System.currentTimeMillis()
)
