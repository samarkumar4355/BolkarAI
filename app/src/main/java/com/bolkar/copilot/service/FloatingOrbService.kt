package com.bolkar.copilot.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.TextView
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import com.bolkar.copilot.ai.AiReasoningEngine
import com.bolkar.copilot.data.AppPreferences
import com.bolkar.copilot.data.ConversationSessionStore
import com.bolkar.copilot.device.ContactMatch
import com.bolkar.copilot.device.DeviceActionController
import com.bolkar.copilot.model.ActionType
import com.bolkar.copilot.model.AgentAction
import com.bolkar.copilot.model.ScreenSnapshot
import com.bolkar.copilot.model.ConversationSession
import com.bolkar.copilot.model.ConfirmationGate
import com.bolkar.copilot.ui.MainActivity
import com.bolkar.copilot.ui.PixelMascotView
import com.bolkar.copilot.voice.LocalWakeWordDetector
import com.bolkar.copilot.voice.VoiceDialogueManager
import com.bolkar.copilot.voice.WakeWordHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

class FloatingOrbService : Service(),
    VoiceDialogueManager.Listener,
    BolKarAccessibilityService.ScreenStateListener {

    companion object {
        private const val TAG = "BolKarVoice"
        private const val CHANNEL_ID = "bolkar_floating_orb_channel"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_START_VOICE_LOOP = "com.bolkar.copilot.ACTION_START_VOICE_LOOP"
        const val ACTION_REFRESH_WAKE_NAME = "com.bolkar.copilot.ACTION_REFRESH_WAKE_NAME"
        const val ACTION_STOP_ASSISTANT = "com.bolkar.copilot.ACTION_STOP_ASSISTANT"

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private data class PendingContactChoice(
        val actionType: ActionType,
        val messageText: String,
        val candidates: List<ContactMatch>
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var windowManager: WindowManager
    private lateinit var layoutParams: WindowManager.LayoutParams
    private lateinit var prefs: AppPreferences
    private lateinit var aiEngine: AiReasoningEngine
    private lateinit var voiceManager: VoiceDialogueManager
    private lateinit var wakeWordDetector: LocalWakeWordDetector
    private lateinit var deviceController: DeviceActionController
    private lateinit var telephonyManager: TelephonyManager
    private lateinit var sessionStore: ConversationSessionStore
    private var session = ConversationSession()

    private var rootContainer: LinearLayout? = null
    private lateinit var orbPillLayout: LinearLayout
    private lateinit var btnInCallCut: TextView
    private lateinit var mascotView: PixelMascotView
    private lateinit var orbStatusText: TextView
    private lateinit var minimalStatusBubble: LinearLayout
    private lateinit var tvLiveStatus: TextView
    private lateinit var tvHeardText: TextView
    private lateinit var tvConversationHistory: TextView
    private lateinit var tvConfirmationText: TextView
    private lateinit var actionControls: LinearLayout
    private lateinit var confirmControl: TextView
    private lateinit var contactChoices: LinearLayout
    private lateinit var waveformText: TextView
    private lateinit var btnPanelToggle: TextView
    private var panelExpanded = true
    private var waveformAnimator: ObjectAnimator? = null

    private var isInActiveCommandMode = false
    private var isPinSafePaused = false
    private var isPhoneCallActive = false
    private var isInCallMicLocked = false
    private var partialWakeFlashed = false
    private val screenApproval = ConfirmationGate<AgentAction>({ android.os.SystemClock.elapsedRealtime() })
    private val externalApproval = ConfirmationGate<() -> Unit>({ android.os.SystemClock.elapsedRealtime() })
    private var pendingConfirmationAction: AgentAction?
        get() = screenApproval.peek()
        set(value) {
            if (value == null) screenApproval.cancel()
            else screenApproval.propose(value, session.screenSignature)
        }
    private var pendingContactChoice: PendingContactChoice? = null
    private var pendingExternalAction: (() -> Unit)?
        get() = externalApproval.peek()
        set(value) {
            if (value == null) externalApproval.cancel()
            else externalApproval.propose(value, session.screenSignature)
        }
    private var lastUndoAction: AgentAction? = null
    private var lastFailedRequest: String? = null
    private var responseStarted = 0L
    private var requestGeneration = 0L
    private var latestAutoSnapshot: ScreenSnapshot? = null
    private val recentTurns = ArrayDeque<Pair<String, String>>()

    private var telephonyCallback: Any? = null
    @Suppress("DEPRECATION")
    private var legacyPhoneStateListener: PhoneStateListener? = null

    private val collapseToStandbyRunnable = Runnable {
        if (!isInActiveCommandMode && !isPinSafePaused) {
            minimalStatusBubble.visibility = View.GONE
            applyStandbyPillVisual()
        }
    }
    private val sessionTimeoutRunnable = Runnable {
        if (isInActiveCommandMode && !isPinSafePaused) {
            requestGeneration++
            pendingConfirmationAction = null
            pendingExternalAction = null
            pendingContactChoice = null
            showAndSpeak("Session paused", "I paused this conversation for your privacy. Tap BolKar when you’re ready to continue.", expectFollowUp = false)
            isInActiveCommandMode = false
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        prefs = AppPreferences(this)
        aiEngine = AiReasoningEngine(prefs)
        voiceManager = VoiceDialogueManager(this, this)
        wakeWordDetector = LocalWakeWordDetector(
            context = this,
            onWakeWord = { mainHandler.post {
                if (prefs.alwaysOnWakeWord && !isPinSafePaused && !isInActiveCommandMode) {
                    voiceManager.playActivationFeedback(playTone = true)
                    triggerActiveListeningSession()
                }
            } },
            onStatus = { status -> mainHandler.post { updateWakeNotification(status) } },
        )
        deviceController = DeviceActionController(this)
        sessionStore = ConversationSessionStore(this)
        session = sessionStore.load() ?: ConversationSession()
        telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        BolKarAccessibilityService.screenStateListener = this

        startForegroundNotification()
        registerTelephonyCallListener()

        if (Settings.canDrawOverlays(this)) {
            createFloatingOverlayWindow()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_ASSISTANT) {
            prefs.alwaysOnWakeWord = false
            if (::wakeWordDetector.isInitialized) wakeWordDetector.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        if (rootContainer == null && Settings.canDrawOverlays(this)) {
            createFloatingOverlayWindow()
        }
        when (intent?.action) {
            ACTION_REFRESH_WAKE_NAME -> {
                stopWakeWordListening()
                mascotView.layoutParams = LinearLayout.LayoutParams(dp(48).coerceAtLeast(dp(prefs.mascotSizeDp)), dp(48).coerceAtLeast(dp(prefs.mascotSizeDp)))
                mascotView.spriteSizeDp = prefs.mascotSizeDp
                layoutParams.y = dp(prefs.orbPositionY)
                if (!isInActiveCommandMode && !isPinSafePaused) {
                    applyStandbyPillVisual()
                    mainHandler.postDelayed({ startWakeWordListening() }, 250L)
                }
            }
            ACTION_START_VOICE_LOOP -> {
                stopWakeWordListening()
                triggerActiveListeningSession()
            }
            else -> {
                // Listen locally for the wake phrase. Start speech recognition only after wake.
                applyStandbyPillVisual()
                startWakeWordListening()
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep always-on wake word alive even when user swipes the app away from Recents
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        isInActiveCommandMode = false
        mainHandler.removeCallbacks(collapseToStandbyRunnable)
        mainHandler.removeCallbacks(sessionTimeoutRunnable)
        waveformAnimator?.cancel()
        unregisterTelephonyCallListener()
        if (BolKarAccessibilityService.screenStateListener === this) {
            BolKarAccessibilityService.screenStateListener = null
        }
        voiceManager.destroy()
        if (::wakeWordDetector.isInitialized) wakeWordDetector.destroy()
        serviceScope.cancel()
        rootContainer?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        rootContainer = null
        super.onDestroy()
    }

    private fun wakePromptLabel(): String {
        val name = prefs.assistantName
        return "Hey $name"
    }

    private fun applyStandbyPillVisual() {
        if (::minimalStatusBubble.isInitialized && minimalStatusBubble.visibility == View.GONE) {
            setWaveformActive(false)
            rootContainer?.visibility = if (prefs.hideMascotWhenIdle || isPinSafePaused) View.GONE else View.VISIBLE
        }
        if (::orbStatusText.isInitialized) {
            orbStatusText.visibility = View.GONE
            orbPillLayout.setPadding(0, 0, 0, 0)
            orbPillLayout.background = null
            orbPillLayout.elevation = 0f
            if (minimalStatusBubble.visibility == View.GONE) dockMascot()
        }
        val prompt = wakePromptLabel()
        when {
            isPinSafePaused -> updateOrbVisualState("🔒", "PIN Safe", "#334155", "#64748B")
            isPhoneCallActive && isInCallMicLocked -> updateOrbVisualState("📞", "In Call • Tap / Speaker", "#1E293B", "#38BDF8")
            isPhoneCallActive -> updateOrbVisualState("📞", "In Call • $prompt", "#1E1B4B", "#38BDF8")
            else -> updateOrbVisualState("✨", prompt, "#1E1B4B", "#818CF8")
        }
    }

    private fun presentAssistant() {
        if (isPinSafePaused) return
        rootContainer?.visibility = View.VISIBLE
        layoutParams.x = layoutParams.x.coerceIn(0, (resources.displayMetrics.widthPixels - dp(303)).coerceAtLeast(0))
        layoutParams.y = layoutParams.y.coerceIn(dp(24), (resources.displayMetrics.heightPixels - dp(440)).coerceAtLeast(dp(24)))
        rootContainer?.let { windowManager.updateViewLayout(it, layoutParams) }
    }

    private fun dockMascot() {
        if (rootContainer == null) return
        val screen = resources.displayMetrics
        val rightSide = when (prefs.mascotDockEdge) {
            "right" -> true
            "left" -> false
            else -> layoutParams.x > screen.widthPixels / 2
        }
        layoutParams.x = if (rightSide) (screen.widthPixels - dp(prefs.mascotSizeDp.coerceAtLeast(48))).coerceAtLeast(0) else 0
        layoutParams.y = layoutParams.y.coerceIn(dp(24), (screen.heightPixels - dp(80)).coerceAtLeast(dp(24)))
        prefs.orbPositionX = (layoutParams.x / screen.density).toInt()
        prefs.orbPositionY = (layoutParams.y / screen.density).toInt()
        rootContainer?.let { windowManager.updateViewLayout(it, layoutParams) }
    }

    private fun registerTelephonyCallListener() {
        try {
            if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
                @Suppress("DEPRECATION")
                val initialState = telephonyManager.callState
                handleCallState(initialState)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                        override fun onCallStateChanged(state: Int) {
                            handleCallState(state)
                        }
                    }
                    telephonyManager.registerTelephonyCallback(mainExecutor, cb)
                    telephonyCallback = cb
                } else {
                    @Suppress("DEPRECATION")
                    val listener = object : PhoneStateListener() {
                        @Deprecated("Deprecated in Java")
                        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                            handleCallState(state)
                        }
                    }
                    @Suppress("DEPRECATION")
                    telephonyManager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                    legacyPhoneStateListener = listener
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun unregisterTelephonyCallListener() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (telephonyCallback as? TelephonyCallback)?.let {
                    telephonyManager.unregisterTelephonyCallback(it)
                }
            } else {
                @Suppress("DEPRECATION")
                legacyPhoneStateListener?.let {
                    telephonyManager.listen(it, PhoneStateListener.LISTEN_NONE)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun handleCallState(state: Int) {
        mainHandler.post {
            when (state) {
                TelephonyManager.CALL_STATE_RINGING -> {
                    // During ringing (before AUDIO_MODE_IN_CALL), Android still allows voice commands!
                    isPhoneCallActive = true
                    voiceManager.setInCallMode(false)
                    if (::btnInCallCut.isInitialized) {
                        btnInCallCut.visibility = View.VISIBLE
                    }
                    if (!isInActiveCommandMode && !isPinSafePaused) {
                        applyStandbyPillVisual()
                    }
                }
                TelephonyManager.CALL_STATE_OFFHOOK -> {
                    isPhoneCallActive = true
                    voiceManager.setInCallMode(true)
                    if (::btnInCallCut.isInitialized) {
                        btnInCallCut.visibility = View.VISIBLE
                    }
                    if (!isInActiveCommandMode && !isPinSafePaused) {
                        applyStandbyPillVisual()
                    }
                }
                TelephonyManager.CALL_STATE_IDLE -> {
                    isPhoneCallActive = false
                    isInCallMicLocked = false
                    voiceManager.setInCallMode(false)
                    if (::btnInCallCut.isInitialized) {
                        btnInCallCut.visibility = View.GONE
                    }
                    if (!isInActiveCommandMode && !isPinSafePaused) {
                        applyStandbyPillVisual()
                    }
                }
            }
        }
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "BolKar Voice Co-Pilot",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }

        startForeground(NOTIFICATION_ID, buildWakeNotification("Say ‘Hey PIP’ to start. Tap to open BolKar."))
    }

    private fun updateWakeNotification(status: String) {
        if (!isRunning) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildWakeNotification(status))
    }

    private fun buildWakeNotification(status: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("BolKar voice wake-up is on")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .addAction(Notification.Action.Builder(null, "Stop listening", PendingIntent.getService(
                this, 1, Intent(this, FloatingOrbService::class.java).apply { action = ACTION_STOP_ASSISTANT },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )).build())
            .setOngoing(true)
            .build()
    }

    private fun startWakeWordListening() {
        if (!::wakeWordDetector.isInitialized || !prefs.alwaysOnWakeWord || isPinSafePaused || isInActiveCommandMode) return
        voiceManager.stopContinuousHotwordStandby()
        wakeWordDetector.start(prefs.assistantName)
    }

    private fun stopWakeWordListening() {
        if (::wakeWordDetector.isInitialized) wakeWordDetector.stop()
        if (::voiceManager.isInitialized) voiceManager.stopContinuousHotwordStandby()
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun roundedBg(
        fillColor: Int,
        radiusDp: Int,
        strokeColor: Int = 0,
        strokeWidthDp: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            if (strokeWidthDp > 0) {
                setStroke(dp(strokeWidthDp), strokeColor)
            }
        }
    }

    private fun createFloatingOverlayWindow() {
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(prefs.orbPositionX)
            y = dp(prefs.orbPositionY)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            contentDescription = "BOLKAR_FLOATING_OVERLAY_ROOT"
            visibility = if (prefs.hideMascotWhenIdle) View.GONE else View.VISIBLE
        }

        orbPillLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(Color.parseColor("#FFF7FF"), 28, Color.parseColor("#D8B4FE"), 2)
            setPadding(dp(14), dp(10), dp(16), dp(10))
            elevation = dp(10).toFloat()
        }

        mascotView = PixelMascotView(this).apply {
            spriteSizeDp = prefs.mascotSizeDp
            layoutParams = LinearLayout.LayoutParams(dp(prefs.mascotSizeDp.coerceAtLeast(48)), dp(prefs.mascotSizeDp.coerceAtLeast(48)))
            contentDescription = "BolKar pixel companion. Tap to talk; drag to move."
        }

        orbStatusText = TextView(this).apply {
            text = wakePromptLabel()
            setTextColor(Color.parseColor("#4C1D95"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), 0, 0, 0)
        }

        orbPillLayout.addView(mascotView)
        orbPillLayout.addView(orbStatusText)

        btnInCallCut = TextView(this).apply {
            text = "✂️ Cut Call"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(Color.parseColor("#DC2626"), 24, Color.parseColor("#FCA5A5"), 2)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            elevation = dp(8).toFloat()
            visibility = if (isPhoneCallActive) View.VISIBLE else View.GONE
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.leftMargin = dp(8)
            layoutParams = lp
            setOnClickListener {
                voiceManager.playActivationFeedback(playTone = false)
                val ok = deviceController.endPhoneCall()
                if (ok) {
                    visibility = View.GONE
                }
            }
        }

        val pillRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        pillRow.addView(orbPillLayout)
        pillRow.addView(btnInCallCut)

        minimalStatusBubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.parseColor("#FFFFFE"), 20, Color.parseColor("#E9D5FF"), 1)
            setPadding(dp(14), dp(12), dp(14), dp(14))
            elevation = dp(12).toFloat()
            visibility = View.GONE
            val lp = LinearLayout.LayoutParams(dp(295), LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.topMargin = dp(6)
            layoutParams = lp
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        btnPanelToggle = TextView(this).apply {
            text = "⌃"
            setTextColor(Color.parseColor("#7C3AED"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, dp(4), 0)
            contentDescription = "Collapse conversation panel"
            setOnClickListener { togglePanel() }
        }

        tvLiveStatus = TextView(this).apply {
            text = "Listening..."
            setTextColor(Color.parseColor("#7C3AED"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnStopClose = TextView(this).apply {
            text = "×"
            setTextColor(Color.parseColor("#7C3AED"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(dp(12), dp(0), dp(2), dp(0))
            minWidth = dp(48)
            minHeight = dp(48)
            gravity = Gravity.CENTER
            contentDescription = "Dismiss assistant"
            setOnClickListener { revertToHotwordStandby() }
        }

        topRow.addView(tvLiveStatus)
        topRow.addView(btnPanelToggle)
        topRow.addView(btnStopClose)

        tvHeardText = TextView(this).apply {
            text = "BolKar heard…"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(7), 0, dp(3))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }

        waveformText = TextView(this).apply {
            text = "▂ ▃ ▅ ▃ ▂"
            setTextColor(Color.parseColor("#C084FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(3), 0, 0)
            visibility = View.GONE
        }

        tvConfirmationText = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#166534"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }

        tvConversationHistory = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }

        actionControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        fun control(label: String, action: () -> Unit): TextView = TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#5B21B6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(Color.parseColor("#F3E8FF"), 16, Color.parseColor("#DDD6FE"), 1)
            gravity = Gravity.CENTER
            setPadding(dp(5), dp(9), dp(5), dp(9))
            setOnClickListener { action() }
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(4) }
        }
        val primaryControls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val secondaryControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        confirmControl = control("Confirm") { processSpokenUtterance("yes") }
        primaryControls.addView(confirmControl)
        primaryControls.addView(control("Cancel") { processSpokenUtterance("cancel") })
        secondaryControls.addView(control("Change") { processSpokenUtterance("change") })
        secondaryControls.addView(control("Repeat") {
            recentTurns.lastOrNull()?.second?.let { voiceManager.speak(it, expectFollowUp = true) }
        })
        actionControls.addView(primaryControls)
        actionControls.addView(secondaryControls)
        contactChoices = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(0, dp(6), 0, 0)
        }

        minimalStatusBubble.addView(topRow)
        minimalStatusBubble.addView(tvHeardText)
        minimalStatusBubble.addView(waveformText)
        minimalStatusBubble.addView(tvConfirmationText)
        minimalStatusBubble.addView(actionControls)
        minimalStatusBubble.addView(contactChoices)

        container.addView(pillRow)
        container.addView(minimalStatusBubble)

        setupDragAndTapTouchListener()

        windowManager.addView(container, layoutParams)
        rootContainer = container
    }

    private fun setupDragAndTapTouchListener() {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        orbPillLayout.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = layoutParams.x
                    initialY = layoutParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) {
                        isDragging = true
                        layoutParams.x = initialX + dx
                        layoutParams.y = initialY + dy
                        rootContainer?.let { windowManager.updateViewLayout(it, layoutParams) }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    prefs.orbPositionX = (layoutParams.x / resources.displayMetrics.density).toInt()
                    prefs.orbPositionY = (layoutParams.y / resources.displayMetrics.density).toInt()
                    if (isDragging && !isInActiveCommandMode) dockMascot()
                    if (!isDragging) {
                        onOrbTapped()
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun onOrbTapped() {
        if (isPinSafePaused) return
        if (isInActiveCommandMode) {
            revertToHotwordStandby()
        } else {
            voiceManager.playActivationFeedback(playTone = true)
            triggerActiveListeningSession()
        }
    }

    private fun togglePanel() {
        panelExpanded = !panelExpanded
        btnPanelToggle.text = if (panelExpanded) "⌃" else "⌄"
        btnPanelToggle.contentDescription = if (panelExpanded) "Collapse conversation panel" else "Expand conversation panel"
        val visibility = if (panelExpanded) View.VISIBLE else View.GONE
        tvHeardText.visibility = visibility
        waveformText.visibility = if (panelExpanded && isInActiveCommandMode) View.VISIBLE else View.GONE
        tvConversationHistory.visibility = if (panelExpanded && tvConversationHistory.text.isNotBlank()) View.VISIBLE else View.GONE
        tvConfirmationText.visibility = if (panelExpanded) tvConfirmationText.visibility else View.GONE
        actionControls.visibility = if (panelExpanded && isInActiveCommandMode) View.VISIBLE else View.GONE
        contactChoices.visibility = if (panelExpanded) contactChoices.visibility else View.GONE
    }

    private fun setWaveformActive(active: Boolean) {
        waveformAnimator?.cancel()
        if (!active || !panelExpanded) {
            waveformText.visibility = View.GONE
            return
        }
        waveformText.visibility = View.VISIBLE
        waveformAnimator = ObjectAnimator.ofFloat(waveformText, View.ALPHA, 0.35f, 1f).apply {
            duration = 520L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun triggerActiveListeningSession(initialCommand: String = "") {
        if (isPinSafePaused) return
        stopWakeWordListening()
        presentAssistant()
        mainHandler.removeCallbacks(collapseToStandbyRunnable)
        isInActiveCommandMode = true
        mainHandler.removeCallbacks(sessionTimeoutRunnable)
        mainHandler.postDelayed(sessionTimeoutRunnable, 90_000L)
        partialWakeFlashed = false

        val snapshot = BolKarAccessibilityService.captureCurrentScreen()
        latestAutoSnapshot = snapshot
        val fieldCount = snapshot.nodes.count { it.isEditable }

        minimalStatusBubble.visibility = View.VISIBLE
        layoutParams.x = layoutParams.x.coerceIn(0, (resources.displayMetrics.widthPixels - dp(303)).coerceAtLeast(0))
        layoutParams.y = layoutParams.y.coerceIn(dp(24), (resources.displayMetrics.heightPixels - dp(440)).coerceAtLeast(dp(24)))
        rootContainer?.let { windowManager.updateViewLayout(it, layoutParams) }
        tvLiveStatus.text = if (fieldCount > 0) "I can help with this form." else "I’m listening."
        tvConfirmationText.visibility = View.GONE
        actionControls.visibility = View.GONE
        contactChoices.visibility = View.GONE

        if (initialCommand.isNotBlank()) {
            voiceManager.pauseStandbyForCommandExecution()
            tvHeardText.text = "\"$initialCommand\""
            processSpokenUtterance(initialCommand)
        } else {
            tvHeardText.text = "What would you like to do?"
            updateOrbVisualState("🔴", "Listening", "#DC2626", "#FCA5A5")
            setWaveformActive(true)
            voiceManager.startListening(VoiceDialogueManager.ListeningMode.ACTIVE_COMMAND)
        }
    }

    private fun revertToHotwordStandby() {
        requestGeneration++
        mainHandler.removeCallbacks(collapseToStandbyRunnable)
        isInActiveCommandMode = false
        partialWakeFlashed = false
        pendingConfirmationAction = null
        pendingContactChoice = null
        pendingExternalAction = null
        mainHandler.removeCallbacks(sessionTimeoutRunnable)
        setWaveformActive(false)
        contactChoices.visibility = View.GONE
        sessionStore.clear()
        voiceManager.cancelListening()
        voiceManager.stopSpeaking()
        minimalStatusBubble.visibility = View.GONE
        applyStandbyPillVisual()
        voiceManager.resumeStandbyAfterCommand(250L)
        mainHandler.postDelayed({ startWakeWordListening() }, 300L)
    }

    private fun updateOrbVisualState(
        icon: String,
        label: String,
        bgColorHex: String,
        strokeColorHex: String = "#818CF8"
    ) {
        mainHandler.post {
            if (!::mascotView.isInitialized) return@post
            mascotView.mood = when {
                label.contains("Listen", true) -> "listening"
                label.contains("Working", true) || label.contains("Thinking", true) -> "thinking"
                label.contains("Speak", true) -> "speaking"
                label.contains("Error", true) -> "error"
                else -> "idle"
            }
            orbStatusText.text = label
            val active = isInActiveCommandMode || minimalStatusBubble.visibility == View.VISIBLE
            orbStatusText.visibility = if (active) View.VISIBLE else View.GONE
            orbPillLayout.setPadding(0, 0, if (active) dp(12) else 0, 0)
            val friendlyBackground = when (label.lowercase(Locale.ROOT)) {
                "listening" -> Color.parseColor("#FFF1F2")
                "working...", "thinking...", "understanding..." -> Color.parseColor("#FFF7ED")
                else -> Color.parseColor("#FFF7FF")
            }
            val friendlyText = when (label.lowercase(Locale.ROOT)) {
                "listening" -> Color.parseColor("#BE123C")
                "working...", "thinking...", "understanding..." -> Color.parseColor("#9A3412")
                else -> Color.parseColor("#4C1D95")
            }
            orbStatusText.setTextColor(friendlyText)
            orbPillLayout.background = roundedBg(
                friendlyBackground,
                28,
                Color.parseColor("#E9D5FF"),
                2
            )
            if (!active) orbPillLayout.background = null
        }
    }

    private fun showAndSpeak(status: String, message: String, expectFollowUp: Boolean) {
        if (isPinSafePaused) return
        presentAssistant()
        if (responseStarted > 0L) {
            prefs.recordLatency("response_ready", android.os.SystemClock.elapsedRealtime() - responseStarted)
            responseStarted = 0L
        }
        mainHandler.removeCallbacks(collapseToStandbyRunnable)
        minimalStatusBubble.visibility = View.VISIBLE
        tvLiveStatus.text = status
        tvConfirmationText.visibility = View.VISIBLE
        tvConfirmationText.text = message
        actionControls.visibility = if (expectFollowUp) View.VISIBLE else View.GONE
        confirmControl.visibility = if (pendingConfirmationAction != null || pendingExternalAction != null) View.VISIBLE else View.GONE
        setWaveformActive(false)
        mainHandler.removeCallbacks(sessionTimeoutRunnable)
        if (expectFollowUp) mainHandler.postDelayed(sessionTimeoutRunnable, 90_000L)
        session = session.copy(
            lastQuestion = if (expectFollowUp) message else session.lastQuestion,
            updatedAt = System.currentTimeMillis()
        )
        sessionStore.save(session)
        if (recentTurns.size >= 8) recentTurns.removeFirst()
        recentTurns.addLast(tvHeardText.text.toString().trim('"') to message)
        tvConversationHistory.text = recentTurns.takeLast(3).joinToString("\n") { (heard, reply) ->
            "${heard.take(48)}\n  ${reply.replace(Regex("\\s+"), " ").take(72)}"
        }
        tvConversationHistory.visibility = if (panelExpanded) View.VISIBLE else View.GONE
        if (!expectFollowUp) {
            // Once TTS finishes, onSpeakingFinished will cleanly collapse bubble & resume standby
            isInActiveCommandMode = false
        }
        voiceManager.speak(message, expectFollowUp = expectFollowUp)
    }

    private fun processSpokenUtterance(utterance: String) {
        val generation = ++requestGeneration
        responseStarted = android.os.SystemClock.elapsedRealtime()
        val trimmed = utterance.trim()
        if (trimmed.isBlank()) {
            revertToHotwordStandby()
            return
        }

        // Strip accidental repeated wake word if user said "Hey Nova" again inside active mode
        val stripped = WakeWordHelper.matchSingle(trimmed, prefs.assistantName)
        val effectiveCommand = if (stripped.matched && stripped.command.isNotBlank()) {
            stripped.command
        } else {
            trimmed
        }

        tvHeardText.text = "BolKar heard: \"$effectiveCommand\""
        tvLiveStatus.text = "Understanding"
        setWaveformActive(false)
        val lower = effectiveCommand.lowercase(Locale.ROOT)

        if (lower in setOf("try again", "retry", "review again")) {
            val retry = lastFailedRequest
            if (retry.isNullOrBlank()) {
                showAndSpeak("Nothing to retry", "There is no failed action to retry.", expectFollowUp = true)
            } else {
                lastFailedRequest = null
                processSpokenUtterance(retry)
            }
            return
        }

        if (lower in setOf("undo", "undo that", "go back", "reverse that")) {
            val undo = lastUndoAction
            if (undo == null) {
                showAndSpeak("Nothing to undo", "There is no reversible action from this session yet.", expectFollowUp = true)
            } else {
                val applied = BolKarAccessibilityService.executeAgentActions(listOf(undo)) == 1
                lastUndoAction = null
                showAndSpeak(if (applied) "Undone" else "Undo unavailable", if (applied) "I reversed the last form change." else "That screen is no longer available, so I could not undo it.", expectFollowUp = !applied)
            }
            return
        }
        if (lower in setOf("start over", "restart", "reset this")) {
            pendingConfirmationAction = null
            pendingExternalAction = null
            pendingContactChoice = null
            lastUndoAction = null
            aiEngine.resetConversation()
            sessionStore.clear()
            showAndSpeak("Starting over", "Okay. I cleared this task. What would you like to do?", expectFollowUp = true)
            return
        }

        if (lower == "change" || lower == "change it" || lower == "edit") {
            pendingExternalAction = null
            pendingConfirmationAction = null
            showAndSpeak("Change details", "Tell me what you would like to change.", expectFollowUp = true)
            return
        }

        // 1. Voice Stop / Cancel
        if (lower == "stop" || lower == "cancel" || lower == "close" || lower == "exit" || lower == "no" || lower == "never mind") {
            pendingConfirmationAction = null
            pendingContactChoice = null
            pendingExternalAction = null
            showAndSpeak("Cancelled", "Okay, I’ll leave it there.", expectFollowUp = false)
            aiEngine.resetConversation()
            return
        }

        // 2. Pending Contact Disambiguation
        val contactChoice = pendingContactChoice
        if (contactChoice != null) {
            pendingContactChoice = null
            val chosen = resolveContactDisambiguation(effectiveCommand, contactChoice.candidates)
            if (chosen != null) {
                prepareContactAction(contactChoice.actionType, chosen, contactChoice.messageText)
            } else {
                showAndSpeak("Contact not matched", "Which contact did you mean? Try saying their full name.", expectFollowUp = true)
            }
            return
        }

        if ((pendingExternalAction != null || pendingConfirmationAction != null) &&
            session.screenSignature.isNotBlank()
        ) {
            val currentScreen = BolKarAccessibilityService.captureCurrentScreen()
            if (currentScreen.signature() != session.screenSignature) {
                pendingExternalAction = null
                pendingConfirmationAction = null
                sessionStore.clear()
                showAndSpeak("Screen changed", "This screen changed, so I stopped. Would you like me to review it again?", expectFollowUp = true)
                return
            }
        }

        // 3. Voice Confirmation ("Yes", "Confirm", "Submit", "OK")
        if (pendingExternalAction != null && lower in setOf("yes", "confirm", "okay", "ok", "send", "call", "proceed")) {
            val action = externalApproval.consume(BolKarAccessibilityService.captureCurrentScreen().signature())
            if (action != null) action.invoke()
            else showAndSpeak("Review expired", "Please ask again so I can review the action.", true)
            sessionStore.clear()
            return
        }
        if (pendingConfirmationAction != null &&
            (lower == "yes" || lower == "confirm" || lower == "submit" || lower == "ok" ||
                lower == "okay" || lower == "proceed" || lower == "go ahead" ||
                lower == "yes submit" || lower == "yes confirm" || lower == "done")
        ) {
            val action = screenApproval.consume(BolKarAccessibilityService.captureCurrentScreen().signature())
            if (action == null) {
                showAndSpeak("Review expired", "Please ask again so I can review the action.", true)
                return
            }
            val applied = BolKarAccessibilityService.executeAgentActions(listOf(action)) == 1
            val reply = if (applied) "I tapped ${action.targetLabel}." else "I couldn’t tap ${action.targetLabel}. Is it still on your screen?"
            sessionStore.clear()
            showAndSpeak(if (applied) "Confirmed" else "Check screen", reply, expectFollowUp = !applied)
            return
        }

        // 4. Auto-read screen & analyze command
        voiceManager.pauseStandbyForCommandExecution()
        updateOrbVisualState("🧠", "Working...", "#B45309", "#FCD34D")
        tvLiveStatus.text = "Understanding..."

        val screenStarted = android.os.SystemClock.elapsedRealtime()
        val snapshot = BolKarAccessibilityService.captureCurrentScreen()
        prefs.recordLatency("screen", android.os.SystemClock.elapsedRealtime() - screenStarted)
        latestAutoSnapshot = snapshot
        session = session.copy(
            taskType = when {
                lower.contains("pay") || lower.contains("upi") -> "payment"
                lower.contains("message") || lower.contains("whatsapp") || lower.contains("sms") -> "message"
                lower.contains("form") || snapshot.nodes.any { it.isEditable } -> "form"
                else -> session.taskType
            },
            packageName = snapshot.packageName,
            formFields = snapshot.nodes
                .filter { it.isEditable && it.text.isNotBlank() }
                .associate { (it.bestLabel().ifBlank { it.viewId }) to it.text },
            screenSignature = snapshot.signature(),
            updatedAt = System.currentTimeMillis()
        )
        sessionStore.save(session)

        serviceScope.launch {
            val decision = aiEngine.analyzeAndDecide(effectiveCommand, snapshot)
            if (generation != requestGeneration || isPinSafePaused) return@launch

            val primaryOsAction = decision.actions.firstOrNull { isOsLevelAction(it.type) }
            if (primaryOsAction != null) {
                val osStarted = android.os.SystemClock.elapsedRealtime()
                executeOsAction(primaryOsAction, decision.spokenResponse)
                prefs.recordLatency("action", android.os.SystemClock.elapsedRealtime() - osStarted)
                return@launch
            }

            if (decision.actions.isNotEmpty()) {
                val fill = decision.actions.firstOrNull { it.type == ActionType.FILL_TEXT }
                if (fill != null) {
                    val previous = snapshot.nodes.firstOrNull { it.index == fill.nodeIndex }?.text.orEmpty()
                    lastUndoAction = fill.copy(textToFill = previous)
                }
                val actionStarted = android.os.SystemClock.elapsedRealtime()
                val applied = BolKarAccessibilityService.executeAgentActions(decision.actions)
                prefs.recordLatency("action", android.os.SystemClock.elapsedRealtime() - actionStarted)
                if (applied < decision.actions.size) {
                    pendingConfirmationAction = null
                    lastFailedRequest = effectiveCommand
                    showAndSpeak("Check screen", "I couldn’t finish that step. Can you check what’s on your screen?", expectFollowUp = true)
                    return@launch
                }
            }

            session = session.copy(screenSignature = BolKarAccessibilityService.captureCurrentScreen().signature())
            pendingConfirmationAction = if (decision.requiresSafetyConfirmation) {
                decision.pendingConfirmationAction
            } else {
                null
            }

            val reviewSummary = if (decision.requiresSafetyConfirmation) {
                val filled = snapshot.nodes
                    .filter { it.isEditable && it.text.isNotBlank() && !it.isPassword }
                    .take(6)
                    .joinToString("\n") { "• ${it.bestLabel()}: ${it.text}" }
                if (filled.isNotBlank()) "$filled\n\n${decision.spokenResponse}\nPlease confirm before I continue."
                else "${decision.spokenResponse}\nPlease confirm before I continue."
            } else decision.spokenResponse

            val status = if (decision.actions.isNotEmpty()) {
                "Review the details"
            } else {
                "Speaking..."
            }
            showAndSpeak(status, reviewSummary, expectFollowUp = decision.expectFollowUp || decision.requiresSafetyConfirmation)
        }
    }

    private fun isOsLevelAction(type: ActionType): Boolean {
        return type !in setOf(
            ActionType.FILL_TEXT,
            ActionType.CLICK_NODE,
            ActionType.SELECT_OPTION,
            ActionType.TOGGLE_CHECKBOX,
            ActionType.PICK_DATE,
            ActionType.UPLOAD_FILE,
            ActionType.SCROLL_DOWN,
            ActionType.SCROLL_UP
        )
    }

    private fun executeOsAction(action: AgentAction, fallbackSpoken: String) {
        when (action.type) {
            ActionType.END_CALL -> {
                val ok = deviceController.endPhoneCall()
                val msg = if (ok) "Call ended." else "Could not end call. Please grant Answer Phone Calls permission."
                showAndSpeak("Call Ended", msg, expectFollowUp = false)
            }

            ActionType.ANSWER_CALL -> {
                val ok = deviceController.answerPhoneCall()
                val msg = if (ok) "Call answered." else "No incoming call to answer."
                showAndSpeak("Call Answered", msg, expectFollowUp = false)
            }

            ActionType.TOGGLE_SPEAKER -> {
                val on = action.textToFill.equals("on", ignoreCase = true)
                deviceController.setSpeakerphone(on)
                val msg = if (on) "Speaker turned on." else "Speaker turned off."
                showAndSpeak("Speaker", msg, expectFollowUp = false)
            }

            ActionType.TOGGLE_MUTE -> {
                val mute = action.textToFill.equals("on", ignoreCase = true)
                deviceController.setMicrophoneMute(mute)
                val msg = if (mute) "Call muted." else "Call unmuted."
                showAndSpeak("Microphone", msg, expectFollowUp = false)
            }

            ActionType.CALL_CONTACT,
            ActionType.WHATSAPP_SEND,
            ActionType.SMS_SEND -> handleContactBasedAction(action)

            ActionType.GOOGLE_SEARCH_AND_READ -> handleGoogleSearchAndRead(action.textToFill)

            ActionType.READ_SCREEN_ALOUD -> handleReadScreenAloud(action.textToFill)

            ActionType.OPEN_APP -> {
                val opened = deviceController.openAppByName(action.targetLabel)
                if (opened != null) {
                    showAndSpeak("Opened $opened", "Opened $opened.", expectFollowUp = false)
                } else {
                    showAndSpeak("App not found", "I couldn't find an app named ${action.targetLabel}.", expectFollowUp = true)
                }
            }

            ActionType.YOUTUBE_PLAY -> {
                deviceController.openYouTubeSearch(action.textToFill)
                showAndSpeak("YouTube", "Searching YouTube for ${action.textToFill}.", expectFollowUp = false)
            }

            ActionType.MAPS_NAVIGATE -> {
                deviceController.openMapsNavigation(action.textToFill)
                showAndSpeak("Maps", "Opening Maps for ${action.textToFill}.", expectFollowUp = false)
            }

            ActionType.SET_ALARM -> {
                val parts = action.textToFill.split(":")
                val hr = parts.getOrNull(0)?.toIntOrNull() ?: 7
                val min = parts.getOrNull(1)?.toIntOrNull() ?: 0
                val ok = deviceController.setAlarm(hr, min, action.targetLabel)
                val msg = if (ok) "Alarm set for ${action.textToFill}." else "Could not open Clock to set alarm."
                showAndSpeak("Alarm", msg, expectFollowUp = false)
            }

            ActionType.SET_TIMER -> {
                val secs = action.textToFill.toIntOrNull() ?: 60
                val ok = deviceController.setTimer(secs, action.targetLabel)
                val msg = if (ok) fallbackSpoken.ifBlank { "Timer started." } else "Could not start timer."
                showAndSpeak("Timer", msg, expectFollowUp = false)
            }

            ActionType.FLASHLIGHT -> {
                val on = action.textToFill.equals("on", ignoreCase = true)
                val ok = deviceController.setFlashlight(on)
                val msg = if (ok) {
                    if (on) "Flashlight turned on." else "Flashlight turned off."
                } else {
                    "Flashlight is not available."
                }
                showAndSpeak("Flashlight", msg, expectFollowUp = false)
            }

            ActionType.VOLUME_CONTROL -> {
                val msg = deviceController.adjustVolume(action.textToFill)
                showAndSpeak("Volume", msg, expectFollowUp = false)
            }

            ActionType.DEVICE_INFO -> {
                val summary = deviceController.getDeviceInfoSummary(action.textToFill)
                showAndSpeak("Phone Info", summary, expectFollowUp = false)
            }

            ActionType.NAV_BACK,
            ActionType.NAV_HOME,
            ActionType.NAV_RECENTS,
            ActionType.OPEN_NOTIFICATIONS,
            ActionType.TAKE_SCREENSHOT -> {
                val ok = BolKarAccessibilityService.performGlobalNav(action.type)
                val msg = if (ok) fallbackSpoken.ifBlank { "Done." } else "Enable Accessibility Auto-Reader for system navigation."
                showAndSpeak("Navigation", msg, expectFollowUp = false)
            }

            else -> {
                showAndSpeak("Done", fallbackSpoken.ifBlank { "Done." }, expectFollowUp = false)
            }
        }
    }

    private fun handleContactBasedAction(action: AgentAction) {
        val target = action.targetLabel.trim()
        val hasDigits = target.replace(Regex("[^0-9]"), "").length >= 7 && target.none { it.isLetter() }
        if (!hasDigits && !deviceController.hasPermission(Manifest.permission.READ_CONTACTS)) {
            showAndSpeak(
                "Permission needed",
                "Please grant Contacts permission in BolKar so I can find $target.",
                expectFollowUp = false
            )
            return
        }

        val matches = deviceController.findContacts(target)
        when {
            matches.isEmpty() -> {
                showAndSpeak(
                    "Not found",
                    "I couldn't find $target in your contacts. Please say another name or phone number.",
                    expectFollowUp = true
                )
            }
            matches.size == 1 -> {
                prepareContactAction(action.type, matches.first(), action.textToFill)
            }
            else -> {
                val top = matches.take(3)
                pendingContactChoice = PendingContactChoice(
                    actionType = action.type,
                    messageText = action.textToFill,
                    candidates = top
                )
                val names = top.joinToString(", ") { it.displayName }
                showAndSpeak(
                    "Choose contact",
                    "I found a few matches: $names. Which one did you mean?",
                    expectFollowUp = true
                )
                showContactChoiceButtons(top)
            }
        }
    }

    private fun showContactChoiceButtons(candidates: List<ContactMatch>) {
        contactChoices.removeAllViews()
        candidates.forEachIndexed { index, contact ->
            val button = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(Color.parseColor("#F3E8FF"), 14, Color.parseColor("#DDD6FE"), 1)
                setPadding(dp(8), dp(6), dp(8), dp(6))
                setOnClickListener {
                    pendingContactChoice?.let { pending ->
                        pendingContactChoice = null
                        contactChoices.visibility = View.GONE
                        prepareContactAction(pending.actionType, contact, pending.messageText)
                    }
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { rightMargin = dp(4) }
            }
            val avatar = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { rightMargin = dp(6) }
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageResource(android.R.drawable.sym_def_app_icon)
                contact.photoUri?.let {
                    try { setImageURI(Uri.parse(it)) } catch (_: Exception) { }
                }
            }
            val details = TextView(this).apply {
                text = "${index + 1}. ${contact.displayName}\n•••• ${contact.phoneNumber.takeLast(4)} · ${contact.phoneLabel}"
                setTextColor(Color.parseColor("#5B21B6"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            button.addView(avatar)
            button.addView(details)
            contactChoices.addView(button)
        }
        contactChoices.visibility = View.VISIBLE
    }

    private fun prepareContactAction(type: ActionType, contact: ContactMatch, messageText: String) {
        val verb = when (type) {
            ActionType.CALL_CONTACT -> "call"
            ActionType.WHATSAPP_SEND -> "send this WhatsApp message"
            ActionType.SMS_SEND -> "send this SMS"
            else -> "continue"
        }
        pendingExternalAction = { executeResolvedContactAction(type, contact, messageText) }
        session = session.copy(
            contactName = contact.displayName,
            lastAction = "${verb} ${contact.displayName}",
            pendingConfirmation = verb,
            updatedAt = System.currentTimeMillis()
        )
        sessionStore.save(session)
        val detail = if (messageText.isBlank()) "" else "\nMessage: \"$messageText\""
        val preview = when (type) {
            ActionType.WHATSAPP_SEND, ActionType.SMS_SEND ->
                "To: ${contact.displayName}$detail\n\nShall I $verb?"
            else -> "I found ${contact.displayName}. Shall I $verb?"
        }
        showAndSpeak("Review before action", preview, expectFollowUp = true)
    }

    private fun resolveContactDisambiguation(spoken: String, candidates: List<ContactMatch>): ContactMatch? {
        val lower = spoken.lowercase(Locale.ROOT)
        if (lower.contains("first") || lower == "1" || lower == "one") return candidates.getOrNull(0)
        if (lower.contains("second") || lower == "2" || lower == "two") return candidates.getOrNull(1)
        if (lower.contains("third") || lower == "3" || lower == "three") return candidates.getOrNull(2)
        return candidates.find { it.displayName.lowercase(Locale.ROOT).contains(lower) }
            ?: candidates.find { c -> lower.split(" ").any { word -> word.length > 2 && c.displayName.lowercase(Locale.ROOT).contains(word) } }
    }

    private fun executeResolvedContactAction(type: ActionType, contact: ContactMatch, messageText: String) {
        when (type) {
            ActionType.CALL_CONTACT -> {
                val ok = deviceController.placePhoneCall(contact.phoneNumber)
                val msg = if (ok) "Opened the dialer for ${contact.displayName}. Tap Call to continue." else "Could not open the dialer for ${contact.displayName}."
                showAndSpeak("Call preview", msg, expectFollowUp = false)
            }

            ActionType.WHATSAPP_SEND -> {
                val opened = deviceController.openWhatsAppWithMessage(contact.phoneNumber, messageText)
                if (!opened) {
                    showAndSpeak("WhatsApp Error", "Could not open WhatsApp.", expectFollowUp = false)
                    return
                }
                tvLiveStatus.text = "Sending WhatsApp..."
                tvConfirmationText.visibility = View.VISIBLE
                tvConfirmationText.text = "Sending \"$messageText\" to ${contact.displayName}..."
                updateOrbVisualState("💬", "Sending...", "#15803D", "#86EFAC")

                serviceScope.launch {
                    var sent = false
                    for (attempt in 1..12) {
                        delay(450L)
                        if (BolKarAccessibilityService.tryClickWhatsAppSendButton()) {
                            sent = true
                            break
                        }
                    }
                    val finalMsg = if (sent) {
                        "Sent \"$messageText\" to ${contact.displayName} on WhatsApp."
                    } else {
                        "Opened WhatsApp for ${contact.displayName} with \"$messageText\" ready."
                    }
                    showAndSpeak(if (sent) "WhatsApp Sent" else "WhatsApp Ready", finalMsg, expectFollowUp = false)
                }
            }

            ActionType.SMS_SEND -> {
                val (ok, detail) = deviceController.sendSms(contact.phoneNumber, messageText)
                showAndSpeak(if (ok) "SMS draft ready" else "SMS Error", detail, expectFollowUp = false)
            }

            else -> {}
        }
    }

    private fun handleGoogleSearchAndRead(query: String) {
        deviceController.openGoogleSearch(query)
        updateOrbVisualState("🔍", "Searching...", "#0284C7", "#7DD3FC")
        tvLiveStatus.text = "Searching Google..."
        tvConfirmationText.visibility = View.VISIBLE
        tvConfirmationText.text = "Opening Google for \"$query\" and reading the answer..."

        serviceScope.launch {
            delay(3200L)
            val scrapedText = BolKarAccessibilityService.extractReadableScreenText(2600)
            val spokenAnswer = aiEngine.summarizeGoogleSearchFromScreen(query, scrapedText)
            showAndSpeak("Google Answer", spokenAnswer, expectFollowUp = false)
        }
    }

    private fun handleReadScreenAloud(userRequest: String) {
        updateOrbVisualState("📖", "Reading...", "#0284C7", "#7DD3FC")
        tvLiveStatus.text = "Reading screen..."
        serviceScope.launch {
            val scraped = BolKarAccessibilityService.extractReadableScreenText(2600)
            val summary = aiEngine.summarizeScreenForReadingAloud(scraped, userRequest)
            showAndSpeak("Reading Screen", summary, expectFollowUp = false)
        }
    }

    // --- VoiceDialogueManager.Listener ---

    override fun onListeningStarted(mode: VoiceDialogueManager.ListeningMode) {
        if (mode == VoiceDialogueManager.ListeningMode.ACTIVE_COMMAND) {
            updateOrbVisualState("🔴", "Listening", "#DC2626", "#FCA5A5")
            setWaveformActive(true)
            val fieldCount = latestAutoSnapshot?.nodes?.count { it.isEditable } ?: 0
            tvLiveStatus.text = if (fieldCount > 0) "Listening • $fieldCount fields ready" else "Listening..."
        } else if (!partialWakeFlashed && !isInActiveCommandMode) {
            applyStandbyPillVisual()
        }
    }

    override fun onPartialHypotheses(hypotheses: List<String>, mode: VoiceDialogueManager.ListeningMode) {
        val primary = hypotheses.firstOrNull() ?: return
        if (mode == VoiceDialogueManager.ListeningMode.ACTIVE_COMMAND) {
            tvHeardText.text = "BolKar heard: \"$primary...\""
        } else {
            // Instant Siri-like visual glow on partial match WITHOUT cutting off the user's one-shot command!
            val match = WakeWordHelper.matchAnyHypothesis(hypotheses, prefs.assistantName)
            if (match.matched) {
                if (!partialWakeFlashed) {
                    presentAssistant()
                    partialWakeFlashed = true
                    Log.d(TAG, "Partial wake word detected: ${match.matchedTranscript}")
                    voiceManager.playActivationFeedback(playTone = false)
                    updateOrbVisualState("✨", "Listening...", "#7C3AED", "#C4B5FD")
                    minimalStatusBubble.visibility = View.VISIBLE
                    tvLiveStatus.text = "${prefs.assistantName} heard you..."
                    tvConfirmationText.visibility = View.GONE
                }
                tvHeardText.text = if (match.command.isNotBlank()) {
                    "\"${match.command}...\""
                } else {
                    "\"${match.matchedTranscript}...\""
                }
            }
        }
    }

    override fun onFinalHypotheses(hypotheses: List<String>, mode: VoiceDialogueManager.ListeningMode): Boolean {
        val primary = hypotheses.firstOrNull() ?: return false
        if (mode == VoiceDialogueManager.ListeningMode.ACTIVE_COMMAND) {
            processSpokenUtterance(primary)
            return true
        } else {
            val match = WakeWordHelper.matchAnyHypothesis(hypotheses, prefs.assistantName)
            partialWakeFlashed = false
            if (match.matched) {
                Log.d(TAG, "FINAL WAKE MATCH! transcript='${match.matchedTranscript}', cmd='${match.command}'")
                voiceManager.playActivationFeedback(playTone = true)
                triggerActiveListeningSession(initialCommand = match.command)
                return true
            } else {
                // Non-wake-word chatter (e.g. normal phone call conversation): stay invisible & keep listening
                if (!isInActiveCommandMode) {
                    minimalStatusBubble.visibility = View.GONE
                    applyStandbyPillVisual()
                }
                return false
            }
        }
    }

    override fun onListeningError(errorCode: Int, errorMessage: String, mode: VoiceDialogueManager.ListeningMode) {
        if (mode == VoiceDialogueManager.ListeningMode.ACTIVE_COMMAND) {
            tvLiveStatus.text = "Standing by"
            tvHeardText.text = errorMessage
            isInActiveCommandMode = false
            voiceManager.resumeStandbyAfterCommand(600L)
            mainHandler.postDelayed({ startWakeWordListening() }, 650L)
            mainHandler.removeCallbacks(collapseToStandbyRunnable)
            mainHandler.postDelayed(collapseToStandbyRunnable, 1600L)
        }
    }

    override fun onSpeakingStarted(text: String) {
        updateOrbVisualState("🔊", "Speaking", "#0D9488", "#5EEAD4")
    }

    override fun onSpeakingFinished(expectFollowUp: Boolean) {
        if (isPinSafePaused) {
            applyStandbyPillVisual()
            return
        }
        if (expectFollowUp) {
            isInActiveCommandMode = true
            updateOrbVisualState("🔴", "Listening", "#DC2626", "#FCA5A5")
            voiceManager.startListening(VoiceDialogueManager.ListeningMode.ACTIVE_COMMAND)
        } else {
            isInActiveCommandMode = false
            applyStandbyPillVisual()
            voiceManager.resumeStandbyAfterCommand(300L)
            mainHandler.postDelayed({ startWakeWordListening() }, 350L)
            mainHandler.removeCallbacks(collapseToStandbyRunnable)
            mainHandler.postDelayed(collapseToStandbyRunnable, 2200L)
        }
    }

    override fun onInCallMicStatusChanged(micLockedByCarrier: Boolean) {
        mainHandler.post {
            isInCallMicLocked = micLockedByCarrier
            if (!isInActiveCommandMode && !isPinSafePaused) {
                applyStandbyPillVisual()
            }
        }
    }

    // --- BolKarAccessibilityService.ScreenStateListener ---

    override fun onScreenAutoRead(snapshot: ScreenSnapshot) {
        latestAutoSnapshot = snapshot
        if (isInActiveCommandMode && !isPinSafePaused) {
            mainHandler.post {
                val fieldCount = snapshot.nodes.count { it.isEditable }
                if (fieldCount > 0 && tvLiveStatus.text.startsWith("Listening")) {
                    tvLiveStatus.text = "Listening • $fieldCount fields ready"
                }
            }
        }
    }

    override fun onSensitivePinScreenChanged(isSensitive: Boolean, reason: String) {
        mainHandler.post {
            isPinSafePaused = isSensitive
            if (isSensitive) {
                requestGeneration++
                pendingConfirmationAction = null
                pendingExternalAction = null
                setWaveformActive(false)
                rootContainer?.visibility = View.GONE
                isInActiveCommandMode = false
                stopWakeWordListening()
                updateWakeNotification("PIP paused on this sensitive screen")
                if (prefs.hideOnSensitiveScreens) minimalStatusBubble.visibility = View.GONE
                applyStandbyPillVisual()
                voiceManager.speak("I’ll pause here so you can enter your PIN privately.", expectFollowUp = false)
            } else {
                applyStandbyPillVisual()
                startWakeWordListening()
            }
        }
    }

    override fun onPaymentSuccessDetected(confirmationMessage: String) {
        mainHandler.post {
            isPinSafePaused = false
            minimalStatusBubble.visibility = View.VISIBLE
            tvLiveStatus.text = "Payment Complete"
            tvHeardText.text = ""
            tvConfirmationText.visibility = View.VISIBLE
            tvConfirmationText.text = confirmationMessage
            if (recentTurns.size >= 8) recentTurns.removeFirst()
            recentTurns.addLast("Payment" to confirmationMessage)
            updateOrbVisualState("✅", "Paid", "#15803D", "#86EFAC")
            voiceManager.speak(confirmationMessage, expectFollowUp = false)
        }
    }
}
