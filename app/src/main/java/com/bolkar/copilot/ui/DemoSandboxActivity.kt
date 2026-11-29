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
        UPI("UPI Transfer")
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
            setBackgroundColor(Color.parseColor("#0B0F19"))
            isFillViewport = true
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
            setTextColor(Color.parseColor("#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(6), dp(14), dp(6))
            setOnClickListener { finish() }
        }

        val tvTitle = TextView(this).apply {
            text = "Test Form"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        topRow.addView(btnBack)
        topRow.addView(tvTitle)

        // Two Clean Tabs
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
                    if (tab == SandboxTab.FORM) rightMargin = dp(8)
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
                view.background = roundedBg("#4F46E5", 10)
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
        }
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
            setTextColor(Color.parseColor("#4ADE80"))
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
            setTextColor(Color.parseColor("#38BDF8"))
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
            text = "🔒 Enter UPI PIN • ₹$enteredUpiAmount to $selectedUpiRecipient"
            setTextColor(Color.parseColor("#FDE68A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(12))
        }

        val etPin = EditText(this).apply {
            hint = "4-Digit PIN"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            background = roundedBg("#0F172A", 10, "#475569", 1)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

        val btnConfirmPin = Button(this).apply {
            text = "Confirm PIN"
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
        card.addView(etPin)
        card.addView(btnConfirmPin)
        contentContainer.addView(card)
    }

    private fun completePayment() {
        isSimulatedUpiPinScreen = false
        BolKarAccessibilityService.screenStateListener?.onSensitivePinScreenChanged(false, "")

        val msg = "$enteredUpiAmount rupees sent to $selectedUpiRecipient."
        contentContainer.removeAllViews()
        activeNodes.clear()

        val card = makeCard()
        val tvDone = TextView(this).apply {
            text = "✓ $msg"
            setTextColor(Color.parseColor("#4ADE80"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(8), 0, dp(14))
        }
        card.addView(tvDone)
        addButton(card, 1, "btn_new_pay", "New Transfer", "#4F46E5") {
            selectedUpiRecipient = ""
            switchToTab(SandboxTab.UPI)
        }
        contentContainer.addView(card)

        BolKarAccessibilityService.screenStateListener?.onPaymentSuccessDetected(msg)
    }

    private fun makeCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#111827", 16, "#1F2937", 1)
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
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = roundedBg("#1E293B", 10, "#334155", 1)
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
