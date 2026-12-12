package site.gwghome.aicontrol

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Shared native styling for the two setup screens; no UI framework dependency. */
internal class NativeUi(private val activity: Activity) {
    fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    fun params(top: Int = 0): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(top) }

    fun column(padding: Int = 0): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
    }

    fun row(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun text(value: String, size: Float = 14f, color: Int = MUTED, bold: Boolean = false): TextView =
        TextView(activity).apply {
            text = value
            textSize = size
            includeFontPadding = false
            setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setLineSpacing(dp(2).toFloat(), 1f)
        }

    fun card(color: Int = WHITE): LinearLayout = column(20).apply {
        background = shape(color, 22, if (color == WHITE) BORDER else color)
    }

    fun shape(color: Int, radius: Int = 12, stroke: Int = color): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(1), stroke)
        }

    fun badge(value: String, color: Int = GREEN, backgroundColor: Int = GREEN_SOFT): TextView =
        text(value, 12f, color, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = shape(backgroundColor, 20)
        }

    fun button(value: String, primary: Boolean = false, action: () -> Unit): Button =
        Button(activity).apply {
            text = value
            textSize = 14f
            includeFontPadding = false
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isAllCaps = false
            minimumWidth = 0
            minWidth = 0
            minimumHeight = dp(48)
            minHeight = dp(48)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            stateListAnimator = null
            val fill = if (primary) GREEN else SURFACE
            val foreground = if (primary) WHITE else INK
            val states = StateListDrawable().apply {
                addState(intArrayOf(-android.R.attr.state_enabled), shape(DISABLED, 12))
                addState(intArrayOf(android.R.attr.state_focused), shape(fill, 12, GREEN))
                addState(intArrayOf(), shape(fill, 12))
            }
            background = RippleDrawable(ColorStateList.valueOf(0x2402743B), states, null)
            setTextColor(ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(MUTED, foreground),
            ))
            setOnClickListener { action() }
        }

    fun title(container: LinearLayout, value: String, help: String? = null) {
        container.addView(text(value, 18f, INK, true), params())
        help?.let { container.addView(text(it), params(6)) }
    }

    data class SettingsRow(val view: View, private val status: TextView) {
        fun update(value: String, ready: Boolean? = null) {
            if (status.text.toString() != value) status.text = value
            status.setTextColor(if (ready == true) GREEN else MUTED)
        }
    }

    fun settingsRow(parent: LinearLayout, title: String, action: () -> Unit = {}): SettingsRow {
        val row = row().apply {
            minimumHeight = dp(64)
            setPadding(dp(0), dp(10), dp(0), dp(10))
            isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf(0x18027450), shape(WHITE, 8), null)
            setOnClickListener { action() }
        }
        val content = column()
        content.addView(text(title, 14f, INK, true), params())
        val state = text("", 12f)
        content.addView(state, params(4))
        row.addView(content, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(text("›", 18f).apply {
            setPadding(dp(12), 0, 0, 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        parent.addView(row, params(4))
        return SettingsRow(row, state)
    }

    @Suppress("DEPRECATION")
    fun scroll(content: LinearLayout): ScrollView = ScrollView(activity).apply {
        if (!DeviceProfile.detect(activity).isTv) {
            // Avoid focus moving to a button/input and scrolling the first
            // screen when permissions reconnect or a section changes height.
            isFocusableInTouchMode = true
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            requestFocus()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            activity.window.statusBarColor = PAGE
            activity.window.decorView.systemUiVisibility =
                activity.window.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            activity.window.navigationBarColor = PAGE
            activity.window.decorView.systemUiVisibility =
                activity.window.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        setBackgroundColor(PAGE)
        isFillViewport = true
        if (DeviceProfile.detect(activity).isTv) isFocusable = false
        isVerticalScrollBarEnabled = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        // Target 35 is edge-to-edge on new Android versions. Keep content outside
        // the status bar, gesture area and keyboard, including after rotation.
        setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val keyboard = insets.getInsets(WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
            } else {
                view.setPadding(
                    insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom,
                )
            }
            insets
        }
        addView(content, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        requestApplyInsets()
    }

    companion object {
        val PAGE: Int = Color.rgb(244, 247, 249)
        val WHITE: Int = Color.WHITE
        val INK: Int = Color.rgb(24, 39, 48)
        val MUTED: Int = Color.rgb(100, 118, 128)
        val GREEN: Int = Color.rgb(2, 116, 80)
        val GREEN_SOFT: Int = Color.rgb(230, 245, 237)
        val AMBER: Int = Color.rgb(149, 86, 11)
        val AMBER_SOFT: Int = Color.rgb(255, 242, 218)
        val SURFACE: Int = Color.rgb(239, 244, 246)
        val BORDER: Int = Color.rgb(227, 234, 237)
        val DISABLED: Int = Color.rgb(230, 235, 238)
        val HERO: Int = Color.rgb(24, 49, 51)
        val HERO_MUTED: Int = Color.rgb(189, 210, 207)
    }
}
