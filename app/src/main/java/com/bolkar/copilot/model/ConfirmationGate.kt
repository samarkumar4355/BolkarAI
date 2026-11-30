package com.bolkar.copilot.model

/** One-shot approval bound to the reviewed screen. Never restore executable approvals from disk. */
class ConfirmationGate<T>(private val now: () -> Long, private val timeoutMs: Long = 90_000L) {
    private data class Pending<T>(val action: T, val screen: String, val created: Long)
    private var pending: Pending<T>? = null
    fun propose(action: T, screen: String) { pending = Pending(action, screen, now()) }
    fun cancel() { pending = null }
    fun peek(): T? = pending?.action
    fun consume(screen: String): T? {
        val review = pending ?: return null
        pending = null
        if (screen.isBlank() || review.screen != screen || now() - review.created >= timeoutMs) return null
        return review.action
    }
}
