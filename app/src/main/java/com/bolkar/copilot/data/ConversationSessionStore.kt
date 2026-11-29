package com.bolkar.copilot.data

import android.content.Context
import com.bolkar.copilot.model.ConversationSession
import org.json.JSONObject

class ConversationSessionStore(context: Context) {
    private val secure = SecureStore(context)
    private val key = "active_conversation_session"

    fun load(): ConversationSession? {
        val raw = secure.get(key, "")
        if (raw.isBlank()) return null
        return try {
            val json = JSONObject(raw)
            val fields = mutableMapOf<String, String>()
            json.optJSONObject("formFields")?.keys()?.forEach { fields[it] = json.optJSONObject("formFields")?.optString(it).orEmpty() }
            ConversationSession(
                taskType = json.optString("taskType"),
                packageName = json.optString("packageName"),
                contactName = json.optString("contactName"),
                formFields = fields,
                lastQuestion = json.optString("lastQuestion"),
                lastAction = json.optString("lastAction"),
                pendingConfirmation = json.optString("pendingConfirmation"),
                screenSignature = json.optString("screenSignature"),
                updatedAt = json.optLong("updatedAt")
            )
        } catch (_: Exception) { null }
    }

    fun save(session: ConversationSession) {
        val fields = JSONObject()
        session.formFields.forEach { (name, value) -> fields.put(name, value.take(120)) }
        secure.put(key, JSONObject().apply {
            put("taskType", session.taskType)
            put("packageName", session.packageName)
            put("contactName", session.contactName)
            put("formFields", fields)
            put("lastQuestion", session.lastQuestion.take(300))
            put("lastAction", session.lastAction.take(300))
            put("pendingConfirmation", session.pendingConfirmation.take(300))
            put("screenSignature", session.screenSignature)
            put("updatedAt", session.updatedAt)
        }.toString())
    }

    fun clear() = secure.remove(key)
}
