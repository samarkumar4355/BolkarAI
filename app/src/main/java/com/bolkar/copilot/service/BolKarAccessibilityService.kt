package com.bolkar.copilot.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telephony.TelephonyManager
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.bolkar.copilot.data.AppPreferences
import com.bolkar.copilot.device.DeviceActionController
import com.bolkar.copilot.model.ActionType
import com.bolkar.copilot.model.AgentAction
import com.bolkar.copilot.model.ScreenSnapshot
import com.bolkar.copilot.model.UiNodeElement
import java.util.Locale

class BolKarAccessibilityService : AccessibilityService() {

    interface ScreenStateListener {
        fun onScreenAutoRead(snapshot: ScreenSnapshot)
        fun onSensitivePinScreenChanged(isSensitive: Boolean, reason: String)
        fun onPaymentSuccessDetected(confirmationMessage: String)
    }

    /**
     * In-App fallback bridge for DemoSandboxActivity so users can also test
     * inside the built-in sandbox even before enabling System Accessibility in Android Settings.
     */
    interface InAppSandboxBridge {
        fun captureSandboxSnapshot(): ScreenSnapshot?
        fun executeSandboxAction(action: AgentAction): Boolean
    }

    companion object {
        @Volatile
        var instance: BolKarAccessibilityService? = null
            private set

        @Volatile
        var sandboxBridge: InAppSandboxBridge? = null

        @Volatile
        var screenStateListener: ScreenStateListener? = null

        fun isServiceConnected(): Boolean = instance != null

        fun captureCurrentScreen(): ScreenSnapshot {
            val service = instance
            if (service != null) {
                val snap = service.captureScreenSnapshotInternal()
                if (snap.nodes.isNotEmpty() || snap.isSensitivePinScreen) {
                    return snap
                }
            }
            // Fallback to in-app demo sandbox bridge if open
            sandboxBridge?.captureSandboxSnapshot()?.let { return it }

            return ScreenSnapshot(
                packageName = "unknown",
                activityName = "",
                isSensitivePinScreen = false,
                sensitiveReason = "",
                nodes = emptyList()
            )
        }

        fun executeAgentActions(actions: List<AgentAction>): Int {
            var executedCount = 0
            val service = instance
            for (action in actions) {
                var handled = false
                if (service != null) {
                    handled = service.executeSingleActionInternal(action)
                }
                if (!handled && sandboxBridge != null) {
                    handled = sandboxBridge?.executeSandboxAction(action) == true
                }
                if (handled) executedCount++
            }
            return executedCount
        }

        fun performGlobalNav(actionType: ActionType): Boolean {
            return instance?.performGlobalNavInternal(actionType) ?: false
        }

        fun tryClickWhatsAppSendButton(): Boolean {
            return instance?.tryClickWhatsAppSendInternal() ?: false
        }

        fun tryClickEndCallButton(): Boolean {
            return instance?.tryClickCallControlButtonInternal(
                keywords = listOf("end call", "hang up", "disconnect", "decline", "reject", "end_call", "endcall", "disconnect_button")
            ) ?: false
        }

        fun tryClickAnswerCallButton(): Boolean {
            return instance?.tryClickCallControlButtonInternal(
                keywords = listOf("answer", "accept", "pick up", "accept_call", "answer_call")
            ) ?: false
        }

        fun extractReadableScreenText(maxChars: Int = 2600): String {
            val svcText = instance?.extractReadableTextInternal(maxChars) ?: ""
            if (svcText.isNotBlank()) return svcText
            val snap = captureCurrentScreen()
            return snap.nodes
                .mapNotNull { it.text.ifBlank { it.contentDescription }.ifBlank { null } }
                .distinct()
                .joinToString("\n")
                .take(maxChars)
        }
    }

    private var lastLoadedNodes = mutableMapOf<Int, AccessibilityNodeInfo>()
    private var lastActivityName: String = ""
    private var wasSensitivePinScreen: Boolean = false
    private var lastAnnouncedPaymentSuccess: String = ""
    private var lastVolDownPressMs: Long = 0L
    private val screenHandler = Handler(Looper.getMainLooper())
    private var inspectionScheduled = false
    private val inspectScreen = Runnable {
        inspectionScheduled = false
        inspectForSensitivePinOrPaymentCompletion()
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event != null &&
            event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 &&
            event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        ) {
            val now = System.currentTimeMillis()
            if (now - lastVolDownPressMs <= 450L) {
                lastVolDownPressMs = 0L
                try {
                    val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                    @Suppress("DEPRECATION")
                    val state = tm?.callState ?: TelephonyManager.CALL_STATE_IDLE
                    if (state == TelephonyManager.CALL_STATE_OFFHOOK || state == TelephonyManager.CALL_STATE_RINGING) {
                        val ended = DeviceActionController(this).endPhoneCall()
                        if (ended) return true
                    }
                } catch (_: Exception) {
                }
            } else {
                lastVolDownPressMs = now
            }
        }
        return super.onKeyEvent(event)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        try {
            val prefs = AppPreferences(this)
            if (prefs.alwaysOnWakeWord && Settings.canDrawOverlays(this) && !FloatingOrbService.isRunning) {
                val intent = Intent(this, FloatingOrbService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
            }
        } catch (_: Exception) {
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val cls = event.className?.toString() ?: ""
            if (cls.isNotBlank() && !cls.startsWith("android.widget.")) {
                lastActivityName = cls
            }
        }

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                screenHandler.removeCallbacks(inspectScreen)
                inspectionScheduled = false
                inspectForSensitivePinOrPaymentCompletion()
            } else if (!inspectionScheduled) {
                inspectionScheduled = true
                screenHandler.postDelayed(inspectScreen, 150L)
            }
        }
    }

    override fun onInterrupt() {
        // Required override
    }

    override fun onDestroy() {
        screenHandler.removeCallbacks(inspectScreen)
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    private fun getActiveTargetRootNode(): AccessibilityNodeInfo? {
        // Prefer the active application window (skipping our own floating overlay window)
        try {
            val windowList = windows
            if (!windowList.isNullOrEmpty()) {
                for (win in windowList) {
                    if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                        val root = win.root
                        if (root != null) {
                            // Skip our own floating overlay pill if it shows up without activity content
                            val firstText = findFirstText(root)
                            if (firstText != "BOLKAR_FLOATING_OVERLAY_ROOT") {
                                return root
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return rootInActiveWindow
    }

    private fun findFirstText(node: AccessibilityNodeInfo): String {
        val desc = node.contentDescription?.toString() ?: ""
        if (desc == "BOLKAR_FLOATING_OVERLAY_ROOT") return desc
        return ""
    }

    fun captureScreenSnapshotInternal(): ScreenSnapshot {
        val root = getActiveTargetRootNode()
            ?: return ScreenSnapshot(
                packageName = "none",
                activityName = lastActivityName,
                isSensitivePinScreen = false,
                sensitiveReason = "",
                nodes = emptyList()
            )

        val pkg = root.packageName?.toString() ?: "unknown"
        val collected = mutableListOf<UiNodeElement>()
        val nodeRefs = mutableMapOf<Int, AccessibilityNodeInfo>()
        var lastSeenTextLabel = ""
        var nextIndex = 1

        fun traverse(node: AccessibilityNodeInfo?) {
            if (node == null || !node.isVisibleToUser) return

            val desc = node.contentDescription?.toString()?.trim() ?: ""
            // Skip our own floating orb overlay window views
            if (desc == "BOLKAR_FLOATING_OVERLAY_ROOT") return

            val className = node.className?.toString()?.substringAfterLast('.') ?: "View"
            val isEditable = node.isEditable || className.contains("EditText", ignoreCase = true)
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                node.hintText?.toString()?.trim() ?: ""
            } else {
                ""
            }
            val isShowingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText
            val rawText = node.text?.toString()?.trim() ?: ""
            val text = if (node.isPassword || isShowingHint || (isEditable && hint.isNotBlank() && rawText == hint)) "" else rawText
            val viewId = node.viewIdResourceName ?: ""
            val isClickable = node.isClickable
            val isCheckable = node.isCheckable
            val isChecked = node.isChecked
            val isPassword = node.isPassword
            val isRequired = hint.contains("*") || desc.contains("required", true) ||
                viewId.contains("required", true)

            val isMeaningfulLabel = !isEditable && !isClickable && (text.isNotBlank() || desc.isNotBlank())
            if (isMeaningfulLabel && text.length in 1..60) {
                lastSeenTextLabel = text
            }

            if (isEditable || isClickable || isCheckable || isMeaningfulLabel) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val boundsStr = "[${rect.left},${rect.top}][${rect.right},${rect.bottom}]"

                val idx = nextIndex++
                nodeRefs[idx] = node
                collected.add(
                    UiNodeElement(
                        index = idx,
                        viewId = viewId,
                        className = className,
                        text = text,
                        hint = hint,
                        contentDescription = desc,
                        nearbyLabel = if (isEditable && hint.isBlank()) lastSeenTextLabel else "",
                        isEditable = isEditable,
                        isClickable = isClickable,
                        isCheckable = isCheckable,
                        isChecked = isChecked,
                        isPassword = isPassword,
                        bounds = boundsStr,
                        isRequired = isRequired
                    )
                )
            }

            for (i in 0 until node.childCount) {
                traverse(node.getChild(i))
            }
        }

        traverse(root)
        lastLoadedNodes = nodeRefs

        val (isSensitive, reason) = evaluateSensitiveScreen(pkg, collected)
        return ScreenSnapshot(
            packageName = pkg,
            activityName = lastActivityName,
            isSensitivePinScreen = isSensitive,
            sensitiveReason = reason,
            nodes = collected
        )
    }

    private fun evaluateSensitiveScreen(
        packageName: String,
        nodes: List<UiNodeElement>
    ): Pair<Boolean, String> {
        val pkgLower = packageName.lowercase(Locale.ROOT)
        if (pkgLower.contains("org.npci.upi") || pkgLower.contains("npci")) {
            return true to "NPCI UPI PIN Security Screen detected"
        }

        val combinedText = nodes.joinToString(" ") {
            "${it.text} ${it.hint} ${it.contentDescription} ${it.viewId}"
        }.lowercase(Locale.ROOT)

        if (combinedText.contains("enter 4-digit upi pin") ||
            combinedText.contains("enter 6-digit upi pin") ||
            combinedText.contains("enter upi pin") ||
            combinedText.contains("npci upi pin") ||
            combinedText.contains("bolkar_sensitive_upi_pin_screen")
        ) {
            return true to "UPI PIN Entry Screen detected"
        }

        return false to ""
    }

    private fun inspectForSensitivePinOrPaymentCompletion() {
        val snapshot = captureScreenSnapshotInternal()
        screenStateListener?.onScreenAutoRead(snapshot)

        if (snapshot.isSensitivePinScreen != wasSensitivePinScreen) {
            wasSensitivePinScreen = snapshot.isSensitivePinScreen
            screenStateListener?.onSensitivePinScreenChanged(
                snapshot.isSensitivePinScreen,
                snapshot.sensitiveReason
            )
        }

        // Check for post-PIN payment confirmation message (Section 2.4 of Blueprint)
        val confirmNode = snapshot.nodes.find { node ->
            val t = "${node.text} ${node.contentDescription}".lowercase(Locale.ROOT)
            (t.contains("sent to ") && (t.contains("₹") || t.contains("rs"))) ||
                t.contains("payment successful:")
        }
        if (confirmNode != null) {
            val msg = confirmNode.text.ifBlank { confirmNode.contentDescription }
            if (msg.isNotBlank() && msg != lastAnnouncedPaymentSuccess) {
                lastAnnouncedPaymentSuccess = msg
                screenStateListener?.onPaymentSuccessDetected(msg)
            }
        }
    }

    fun executeSingleActionInternal(action: AgentAction): Boolean {
        if (lastLoadedNodes.isEmpty()) {
            captureScreenSnapshotInternal()
        }

        return when (action.type) {
            ActionType.FILL_TEXT -> {
                val targetNode = lastLoadedNodes[action.nodeIndex]
                    ?: findEditableNodeByLabel(action.targetLabel)
                    ?: return false

                targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        action.textToFill
                    )
                }
                targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }

            ActionType.CLICK_NODE -> {
                val rawNode = lastLoadedNodes[action.nodeIndex]
                    ?: findClickableNodeByLabel(action.targetLabel)
                    ?: return false

                var clickableTarget: AccessibilityNodeInfo? = rawNode
                while (clickableTarget != null && !clickableTarget.isClickable) {
                    clickableTarget = clickableTarget.parent
                }
                (clickableTarget ?: rawNode).performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }

            ActionType.SELECT_OPTION,
            ActionType.PICK_DATE,
            ActionType.UPLOAD_FILE -> {
                val rawNode = lastLoadedNodes[action.nodeIndex]
                    ?: findClickableNodeByLabel(action.targetLabel)
                    ?: return false
                var clickableTarget: AccessibilityNodeInfo? = rawNode
                while (clickableTarget != null && !clickableTarget.isClickable) clickableTarget = clickableTarget.parent
                (clickableTarget ?: rawNode).performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }

            ActionType.TOGGLE_CHECKBOX -> {
                val rawNode = lastLoadedNodes[action.nodeIndex]
                    ?: findClickableNodeByLabel(action.targetLabel)
                    ?: return false
                if (rawNode.isCheckable) rawNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                else rawNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }

            ActionType.SCROLL_DOWN -> {
                val scrollable = lastLoadedNodes.values.firstOrNull { it.isScrollable }
                    ?: getActiveTargetRootNode()
                scrollable?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) ?: false
            }

            ActionType.SCROLL_UP -> {
                val scrollable = lastLoadedNodes.values.firstOrNull { it.isScrollable }
                    ?: getActiveTargetRootNode()
                scrollable?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) ?: false
            }

            ActionType.NAV_BACK,
            ActionType.NAV_HOME,
            ActionType.NAV_RECENTS,
            ActionType.OPEN_NOTIFICATIONS,
            ActionType.TAKE_SCREENSHOT -> performGlobalNavInternal(action.type)

            else -> false
        }
    }

    fun performGlobalNavInternal(actionType: ActionType): Boolean {
        return when (actionType) {
            ActionType.NAV_BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            ActionType.NAV_HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            ActionType.NAV_RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            ActionType.OPEN_NOTIFICATIONS -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            ActionType.TAKE_SCREENSHOT -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
                } else {
                    false
                }
            }
            else -> false
        }
    }

    fun tryClickWhatsAppSendInternal(): Boolean {
        val root = getActiveTargetRootNode() ?: return false
        val pkg = root.packageName?.toString()?.lowercase(Locale.ROOT) ?: ""
        if (!pkg.contains("whatsapp")) return false

        // 1. Direct lookup by standard WhatsApp Send button view IDs
        val candidateIds = listOf(
            "com.whatsapp:id/send",
            "com.whatsapp.w4b:id/send"
        )
        for (id in candidateIds) {
            val found = root.findAccessibilityNodeInfosByViewId(id)
            if (!found.isNullOrEmpty()) {
                for (btn in found) {
                    if (btn.isVisibleToUser && btn.isEnabled) {
                        var target: AccessibilityNodeInfo? = btn
                        while (target != null && !target.isClickable) target = target.parent
                        if ((target ?: btn).performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            return true
                        }
                    }
                }
            }
        }

        // 2. Fallback traversal looking for clickable Send button by contentDescription
        fun findAndClickSend(node: AccessibilityNodeInfo?): Boolean {
            if (node == null || !node.isVisibleToUser) return false
            val desc = node.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT) ?: ""
            val resId = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""
            if ((desc == "send" || resId.endsWith(":id/send")) && node.isEnabled) {
                var target: AccessibilityNodeInfo? = node
                while (target != null && !target.isClickable) target = target.parent
                if ((target ?: node).performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            for (i in 0 until node.childCount) {
                if (findAndClickSend(node.getChild(i))) return true
            }
            return false
        }

        return findAndClickSend(root)
    }

    fun tryClickCallControlButtonInternal(keywords: List<String>): Boolean {
        val root = getActiveTargetRootNode() ?: return false

        fun searchAndClick(node: AccessibilityNodeInfo?): Boolean {
            if (node == null || !node.isVisibleToUser) return false
            val desc = node.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT) ?: ""
            val text = node.text?.toString()?.trim()?.lowercase(Locale.ROOT) ?: ""
            val resId = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""
            val combined = "$desc $text $resId"

            if (node.isEnabled && keywords.any { combined.contains(it) }) {
                var target: AccessibilityNodeInfo? = node
                while (target != null && !target.isClickable) target = target.parent
                if ((target ?: node).performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            for (i in 0 until node.childCount) {
                if (searchAndClick(node.getChild(i))) return true
            }
            return false
        }

        return searchAndClick(root)
    }

    fun extractReadableTextInternal(maxChars: Int = 2600): String {
        val root = getActiveTargetRootNode() ?: return ""
        val lines = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        var totalLen = 0

        fun collect(node: AccessibilityNodeInfo?) {
            if (node == null || !node.isVisibleToUser || totalLen >= maxChars) return
            val desc = node.contentDescription?.toString()?.trim() ?: ""
            if (desc == "BOLKAR_FLOATING_OVERLAY_ROOT") return

            val isShowingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText
            val text = if (isShowingHint) "" else (node.text?.toString()?.trim() ?: "")
            val candidate = text.ifBlank { desc }

            if (candidate.length >= 2 && seen.add(candidate)) {
                lines.add(candidate)
                totalLen += candidate.length + 1
            }

            for (i in 0 until node.childCount) {
                collect(node.getChild(i))
            }
        }

        collect(root)
        return lines.joinToString("\n").take(maxChars)
    }

    private fun findEditableNodeByLabel(label: String): AccessibilityNodeInfo? {
        if (label.isBlank()) return null
        val lower = label.lowercase(Locale.ROOT)
        for ((_, node) in lastLoadedNodes) {
            if (!node.isEditable) continue
            val t = "${node.text ?: ""} ${node.contentDescription ?: ""} ${node.viewIdResourceName ?: ""}".lowercase(Locale.ROOT)
            if (t.contains(lower)) return node
        }
        return null
    }

    private fun findClickableNodeByLabel(label: String): AccessibilityNodeInfo? {
        if (label.isBlank()) return null
        val lower = label.lowercase(Locale.ROOT)
        for ((_, node) in lastLoadedNodes) {
            val t = "${node.text ?: ""} ${node.contentDescription ?: ""} ${node.viewIdResourceName ?: ""}".lowercase(Locale.ROOT)
            if (t.contains(lower)) return node
        }
        return null
    }
}
