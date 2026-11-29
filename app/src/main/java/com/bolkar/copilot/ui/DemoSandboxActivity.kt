package com.bolkar.copilot.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.bolkar.copilot.model.ActionType
import com.bolkar.copilot.model.AgentAction
import com.bolkar.copilot.model.ScreenSnapshot
import com.bolkar.copilot.model.UiNodeElement
import com.bolkar.copilot.service.BolKarAccessibilityService

class DemoSandboxActivity : Activity(), BolKarAccessibilityService.InAppSandboxBridge {

    private enum class SandboxTab(val title: String) {
        FORM("Clinic Form"),
        UPI("UPI Transfer"),
        GUIDED("Guided demos")
    }

    private var activeTab = SandboxTab.FORM
    private val tabButtons = mutableMapOf<SandboxTab, TextView>()
    private lateinit var contentContainer: LinearLayout

    private data class SandboxBoundNode(
        val element: UiNodeElement,
        val editText: EditText? = null,
        val clickAction: (() -> Unit)? = null
    )

    private val activeNodes = mutableListOf<SandboxBoundNode>()
    private var isSimulatedUpiPinScreen = false
    private var selectedUpiRecipient = ""
    private var enteredUpiAmount = "250"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(245, 247, 244)
        window.navigationBarColor = Color.rgb(245, 247, 244)
        window.decorView.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
            android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        BolKarAccessibilityService.sandboxBridge = this
        setContentView(buildRootLayout())
        switchToTab(SandboxTab.FORM)
    }

    override fun onResume() {
        super.onResume()
        BolKarAccessibilityService.sandboxBridge = this
    }

    override fun onDestroy() {
        if (BolKarAccessibilityService.sandboxBridge === this) {
            BolKarAccessibilityService.sandboxBridge = null
        }
        super.onDestroy()
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun roundedBg(
        fillHex: String,
        radiusDp: Int,
        strokeHex: String? = null,
        strokeWidthDp: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null && strokeWidthDp > 0) {
                setStroke(dp(strokeWidthDp), Color.parseColor(strokeHex))
            }
        }
    }

    private fun buildRootLayout(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F5F7F4"))
            isFillViewport = true
            fitsSystemWindows = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(120))
        }

        // Minimal Top Bar
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val btnBack = TextView(this).apply {
            text = "← Back"
            setTextColor(Color.parseColor("#21624F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(6), dp(14), dp(6))
            setOnClickListener { finish() }
        }

        val tvTitle = TextView(this).apply {
            text = "Practice space"
            setTextColor(Color.rgb(22,61,52))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        topRow.addView(btnBack)
        topRow.addView(tvTitle)

        // Scenario tabs
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, dp(12))
        }

        for (tab in SandboxTab.values()) {
            val btn = TextView(this).apply {
                text = tab.title
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(12), dp(9), dp(12), dp(9))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (tab != SandboxTab.GUIDED) rightMargin = dp(8)
                }
                setOnClickListener { switchToTab(tab) }
            }
            tabButtons[tab] = btn
            tabRow.addView(btn)
        }

        contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        root.addView(topRow)
        root.addView(tabRow)
        root.addView(contentContainer)
        scroll.addView(root)
        return scroll
    }

    private fun switchToTab(tab: SandboxTab) {
        activeTab = tab
        isSimulatedUpiPinScreen = false
        BolKarAccessibilityService.screenStateListener?.onSensitivePinScreenChanged(false, "")

        for ((t, view) in tabButtons) {
            if (t == tab) {
                view.setTextColor(Color.WHITE)
                view.background = roundedBg("#21624F", 10)
            } else {
                view.setTextColor(Color.parseColor("#94A3B8"))
                view.background = roundedBg("#1E293B", 10)
            }
        }

        contentContainer.removeAllViews()
        activeNodes.clear()

        when (tab) {
            SandboxTab.FORM -> buildFormScenario()
            SandboxTab.UPI -> buildUpiScenario()
            SandboxTab.GUIDED -> buildGuidedScenarios()
        }
    }

    private fun buildGuidedScenarios() {
        val intro = TextView(this).apply {
            text = "Try the safety-critical flows that BolKar should handle conversationally. Each card explains what to say and what the assistant should do."
            setTextColor(Color.parseColor("#3D584B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(4), dp(4), dp(4), dp(14))
        }
        contentContainer.addView(intro)

        guidedCard("Two matching contacts", "Say: ‘Message Rahul’. BolKar must show Rahul Sharma and Rahul Verma, then wait for your choice.") {
            switchToTab(SandboxTab.UPI)
            Toast.makeText(this, "Try ‘message Rahul’ from the orb", Toast.LENGTH_LONG).show()
        }
        guidedCard("Missing and invalid form fields", "Say: ‘Fill my clinic form’. Leave Age or Pincode blank, or enter an invalid value, and BolKar should explain what is needed.") {
            switchToTab(SandboxTab.FORM)
            Toast.makeText(this, "Try ‘fill my clinic form’ from the orb", Toast.LENGTH_LONG).show()
        }
        guidedCard("Message preview", "Before sending, BolKar should read the recipient and exact message, then wait for Send or Confirm.") {
            Toast.makeText(this, "Try ‘send a WhatsApp message to Rahul’", Toast.LENGTH_LONG).show()
        }
        guidedCard("Suspicious UPI request", "A request to enter a PIN to receive money must be blocked with a clear scam warning.") {
            switchToTab(SandboxTab.UPI)
            Toast.makeText(this, "Try ‘send ₹250 to Rahul’ and observe the PIN handoff", Toast.LENGTH_LONG).show()
        }
        guidedCard("Hindi screen explanation", "Say: ‘Hindi mein bolo’ or ‘screen samjhao’. Fixed system prompts should follow the selected language.") {
            Toast.makeText(this, "Switch language in Settings, then try the orb", Toast.LENGTH_LONG).show()
        }
    }

    private fun guidedCard(title: String, description: String, onClick: () -> Unit) {
        val card = makeCard()
        val heading = TextView(this).apply {
            text = title
            setTextColor(Color.rgb(22, 61, 52))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val body = TextView(this).apply {
            text = description
            setTextColor(Color.parseColor("#52665B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(6), 0, dp(10))
        }
        val tryButton = Button(this).apply {
            text = "Try this scenario"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundedBg("#21624F", 10)
            setOnClickListener { onClick() }
        }
        card.addView(heading)
        card.addView(body)
        card.addView(tryButton)
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = dp(12)
        card.layoutParams = lp
        contentContainer.addView(card)
    }

    private fun buildFormScenario() {
        val card = makeCard()
        val etName = addEditField(card, 1, "et_full_name", "Full Name")
        val etAge = addEditField(card, 2, "et_age", "Age")
        val etGender = addEditField(card, 3, "et_gender", "Gender")
        val etCity = addEditField(card, 4, "et_city", "City")
        val etPincode = addEditField(card, 5, "et_pincode", "Pincode")
        val etAddress = addEditField(card, 6, "et_address", "Address")
        val etEmail = addEditField(card, 7, "et_email", "Email")

        val tvResult = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#246546"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(10), 0, 0)
            visibility = View.GONE
        }

        addButton(card, 8, "btn_submit", "Submit", "#16A34A") {
            tvResult.visibility = View.VISIBLE
            tvResult.text = "✓ Submitted: ${etName.text}, ${etAge.text}, ${etGender.text}, ${etCity.text} ${etPincode.text}"
            Toast.makeText(this, "Form Submitted", Toast.LENGTH_SHORT).show()
        }

        card.addView(tvResult)
        contentContainer.addView(card)
    }

    private fun buildUpiScenario() {
        if (isSimulatedUpiPinScreen) {
            showPinScreen()
            return
        }

        val card = makeCard()
        val tvSelected = TextView(this).apply {
            text = if (selectedUpiRecipient.isBlank()) "Recipient: Not selected" else "Recipient: $selectedUpiRecipient"
            setTextColor(Color.parseColor("#21624F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(6))
        }
        card.addView(tvSelected)

        addButton(card, 1, "btn_rahul_sharma", "Rahul Sharma", "#1E293B") {
            selectedUpiRecipient = "Rahul Sharma"
            tvSelected.text = "Recipient: Rahul Sharma"
        }

        addButton(card, 2, "btn_rahul_verma", "Rahul Verma", "#1E293B") {
            selectedUpiRecipient = "Rahul Verma"
            tvSelected.text = "Recipient: Rahul Verma"
        }

        val etAmount = addEditField(card, 3, "et_amount", "Amount")

        addButton(card, 4, "btn_proceed_to_pay", "Proceed to Pay", "#16A34A") {
            enteredUpiAmount = etAmount.text.toString().ifBlank { "250" }
            if (selectedUpiRecipient.isBlank()) selectedUpiRecipient = "Rahul Sharma"
            showPinScreen()
        }

        contentContainer.addView(card)
    }

    private fun showPinScreen() {
        isSimulatedUpiPinScreen = true
        contentContainer.removeAllViews()
        activeNodes.clear()

        BolKarAccessibilityService.screenStateListener?.onSensitivePinScreenChanged(
            true,
            "NPCI UPI PIN Screen"
        )

        val card = makeCard()
        val tvInfo = TextView(this).apply {
            text = "Practice payment of ₹$enteredUpiAmount to $selectedUpiRecipient. In a payment app, this step is private."
            setTextColor(Color.parseColor("#3D584B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(12))
        }

        val btnConfirmPin = Button(this).apply {
            text = "Finish practice payment"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg("#059669", 10)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46))
            lp.topMargin = dp(12)
            layoutParams = lp
            setOnClickListener { completePayment() }
        }

        card.addView(tvInfo)
        card.addView(btnConfirmPin)
        contentContainer.addView(card)
    }

    private fun completePayment() {
        isSimulatedUpiPinScreen = false
        BolKarAccessibilityService.screenStateListener?.onSensitivePinScreenChanged(false, "")

        val msg = "Practice complete. No money was sent."
        contentContainer.removeAllViews()
        activeNodes.clear()

        val card = makeCard()
        val tvDone = TextView(this).apply {
            text = "✓ $msg"
            setTextColor(Color.parseColor("#246546"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(8), 0, dp(14))
        }
        card.addView(tvDone)
        addButton(card, 1, "btn_new_pay", "New Transfer", "#21624F") {
            selectedUpiRecipient = ""
            switchToTab(SandboxTab.UPI)
        }
        contentContainer.addView(card)

        BolKarAccessibilityService.screenStateListener?.onPaymentSuccessDetected(msg)
    }

    private fun makeCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#FFFFFF", 18, "#D8E1D9", 1)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
    }

    private fun addEditField(
        parent: LinearLayout,
        index: Int,
        viewId: String,
        label: String
    ): EditText {
        val et = EditText(this).apply {
            hint = label
            contentDescription = label
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.rgb(22,61,52))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            background = roundedBg("#F5F7F4", 10, "#B5C5BA", 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setSingleLine(true)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46))
            lp.bottomMargin = dp(10)
            layoutParams = lp
        }
        parent.addView(et)

        activeNodes.add(
            SandboxBoundNode(
                element = UiNodeElement(
                    index = index,
                    viewId = viewId,
                    className = "EditText",
                    text = "",
                    hint = label,
                    contentDescription = label,
                    nearbyLabel = label,
                    isEditable = true,
                    isClickable = true,
                    isCheckable = false,
                    isChecked = false,
                    isPassword = false,
                    bounds = "[0,0][600,80]"
                ),
                editText = et
            )
        )
        return et
    }

    private fun addButton(
        parent: LinearLayout,
        index: Int,
        viewId: String,
        label: String,
        bgHex: String,
        onClick: () -> Unit
    ): Button {
        val btn = Button(this).apply {
            text = label
            contentDescription = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(bgHex, 10)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46))
            lp.topMargin = dp(6)
            lp.bottomMargin = dp(6)
            layoutParams = lp
            setOnClickListener { onClick() }
        }
        parent.addView(btn)

        activeNodes.add(
            SandboxBoundNode(
                element = UiNodeElement(
                    index = index,
                    viewId = viewId,
                    className = "Button",
                    text = label,
                    hint = "",
                    contentDescription = label,
                    nearbyLabel = "",
                    isEditable = false,
                    isClickable = true,
                    isCheckable = false,
                    isChecked = false,
                    isPassword = false,
                    bounds = "[0,0][600,90]"
                ),
                clickAction = onClick
            )
        )
        return btn
    }

    override fun captureSandboxSnapshot(): ScreenSnapshot {
        val currentElements = activeNodes.map { bound ->
            val liveText = bound.editText?.text?.toString()?.trim() ?: bound.element.text
            bound.element.copy(text = liveText)
        }
        return ScreenSnapshot(
            packageName = packageName,
            activityName = "DemoSandboxActivity (${activeTab.name})",
            isSensitivePinScreen = isSimulatedUpiPinScreen,
            sensitiveReason = if (isSimulatedUpiPinScreen) "NPCI UPI PIN Screen" else "",
            nodes = currentElements
        )
    }

    override fun executeSandboxAction(action: AgentAction): Boolean {
        runOnUiThread {
            when (action.type) {
                ActionType.FILL_TEXT -> {
                    val target = activeNodes.find { it.element.index == action.nodeIndex }
                        ?: activeNodes.find {
                            it.editText != null && it.element.bestLabel().equals(action.targetLabel, ignoreCase = true)
                        }
                    target?.editText?.setText(action.textToFill)
                }

                ActionType.CLICK_NODE -> {
                    val target = activeNodes.find { it.element.index == action.nodeIndex }
                        ?: activeNodes.find {
                            it.clickAction != null && it.element.bestLabel().contains(action.targetLabel, ignoreCase = true)
                        }
                    target?.clickAction?.invoke()
                }

                else -> {}
            }
        }
        return true
    }
}
