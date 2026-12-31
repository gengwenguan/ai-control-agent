package site.gwghome.aicontrol

import android.app.Activity
import android.content.res.ColorStateList
import android.content.res.Configuration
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

/** Shared native styling for phone and TV screens; no UI framework dependency. */
internal class NativeUi(private val activity: Activity) {
    val isTv: Boolean = DeviceProfile.detect(activity).isTv
    val isDark: Boolean = isTv ||
        (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES

    val page: Int = if (isDark) Color.rgb(11, 17, 24) else Color.rgb(244, 247, 250)
    val cardBg: Int = if (isDark) Color.rgb(18, 26, 36) else Color.WHITE
    val surface: Int = if (isDark) Color.rgb(25, 35, 48) else Color.rgb(238, 243, 246)
    val ink: Int = if (isDark) Color.rgb(232, 240, 246) else Color.rgb(17, 30, 40)
    val muted: Int = if (isDark) Color.rgb(142, 160, 178) else Color.rgb(82, 100, 114)
    val accent: Int = if (isDark) Color.rgb(56, 201, 176) else Color.rgb(15, 138, 119)
    val onAccent: Int = if (isDark) Color.rgb(7, 26, 23) else Color.WHITE
    val accentSoft: Int = if (isDark) Color.rgb(20, 51, 47) else Color.rgb(225, 243, 238)
    val amber: Int = if (isDark) Color.rgb(240, 164, 78) else Color.rgb(184, 93, 25)
    val amberSoft: Int = if (isDark) Color.rgb(46, 33, 18) else Color.rgb(253, 240, 226)
    val danger: Int = if (isDark) Color.rgb(240, 106, 106) else Color.rgb(196, 62, 62)
    val dangerSoft: Int = if (isDark) Color.rgb(51, 24, 27) else Color.rgb(252, 234, 234)
    val border: Int = if (isDark) Color.rgb(36, 50, 66) else Color.rgb(215, 225, 232)
    val disabled: Int = if (isDark) Color.rgb(22, 31, 42) else Color.rgb(230, 236, 240)
    val focusRing: Int = if (isDark) Color.rgb(108, 242, 218) else accent

    private val rippleColor: Int = if (isDark) 0x2838C9B0 else 0x200F8A77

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

    fun divider(): View = View(activity).apply {
        setBackgroundColor(border)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dp(1))).apply {
            topMargin = dp(12)
            bottomMargin = dp(4)
        }
    }

    fun text(value: String, size: Float = 14f, color: Int = muted, bold: Boolean = false): TextView =
        TextView(activity).apply {
            text = value
            textSize = size
            includeFontPadding = false
            setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setLineSpacing(dp(2).toFloat(), 1f)
        }

    fun card(color: Int = cardBg, strokeColor: Int = if (color == cardBg) border else color): LinearLayout =
        column(if (isTv) 22 else 18).apply {
            background = shape(color, 18, strokeColor)
        }

    fun shape(
        color: Int,
        radius: Int = 12,
        stroke: Int = color,
        strokeWidthDp: Int = 1,
    ): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (strokeWidthDp > 0) setStroke(dp(strokeWidthDp), stroke)
    }

    fun badge(value: String, color: Int = accent, backgroundColor: Int = accentSoft): TextView =
        text(value, if (isTv) 13f else 12f, color, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = shape(backgroundColor, 99, backgroundColor, 0)
        }

    fun button(
        value: String,
        primary: Boolean = false,
        danger: Boolean = false,
        action: () -> Unit,
    ): Button = Button(activity).apply {
        text = value
        textSize = if (isTv) 16f else 14f
        includeFontPadding = false
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        isAllCaps = false
        minimumWidth = 0
        minWidth = 0
        val height = dp(if (isTv) 54 else 48)
        minimumHeight = height
        minHeight = height
        setPadding(dp(14), dp(10), dp(14), dp(10))
        stateListAnimator = null
        val fill = when {
            primary -> accent
            danger -> dangerSoft
            else -> surface
        }
        val defaultStroke = when {
            primary -> accent
            danger -> this@NativeUi.danger
            else -> border
        }
        val focusedStroke = when {
            primary -> if (isDark) Color.WHITE else ink
            danger -> this@NativeUi.danger
            else -> focusRing
        }
        val foreground = when {
            primary -> onAccent
            danger -> this@NativeUi.danger
            else -> ink
        }
        val states = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), shape(disabled, 12, border, 1))
            addState(intArrayOf(android.R.attr.state_focused), shape(fill, 12, focusedStroke, 3))
            addState(intArrayOf(), shape(fill, 12, defaultStroke, 1))
        }
        background = RippleDrawable(ColorStateList.valueOf(rippleColor), states, null)
        setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(muted, foreground),
        ))
        setOnClickListener { action() }
    }

    fun compactButton(
        value: String,
        primary: Boolean = false,
        danger: Boolean = false,
        action: () -> Unit,
    ): Button = button(value, primary, danger, action).apply {
        textSize = 13f
        minimumHeight = dp(40)
        minHeight = dp(40)
        setPadding(dp(12), dp(6), dp(12), dp(6))
    }

    fun topBar(title: String, onBack: () -> Unit): LinearLayout = row().apply {
        val back = Button(activity).apply {
            text = "←"
            textSize = 18f
            isAllCaps = false
            contentDescription = activity.getString(R.string.action_back)
            minimumWidth = 0
            minWidth = 0
            minimumHeight = dp(44)
            minHeight = dp(44)
            setPadding(0, 0, 0, 0)
            stateListAnimator = null
            val states = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), shape(surface, 12, focusRing, 2))
                addState(intArrayOf(), shape(cardBg, 12, border, 1))
            }
            background = RippleDrawable(ColorStateList.valueOf(rippleColor), states, null)
            setTextColor(ink)
            setOnClickListener { onBack() }
        }
        addView(back, LinearLayout.LayoutParams(dp(44), dp(44)))
        val heading = text(title, 20f, ink, true).apply {
            setPadding(dp(12), 0, 0, 0)
        }
        addView(heading, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    fun title(container: LinearLayout, value: String, help: String? = null) {
        container.addView(text(value, if (isTv) 20f else 17f, ink, true), params())
        help?.let { container.addView(text(it, if (isTv) 14f else 13f, muted), params(6)) }
    }

    inner class SettingsRow(
        val view: View,
        private val status: TextView,
        private val dot: View,
    ) {
        fun update(value: String, ready: Boolean? = null) {
            if (status.text.toString() != value) status.text = value
            val color = when (ready) {
                true -> accent
                false -> amber
                null -> muted
            }
            status.setTextColor(color)
            (dot.background as? GradientDrawable)?.setColor(color)
        }
    }

    fun settingsRow(parent: LinearLayout, title: String, action: () -> Unit = {}): SettingsRow {
        val states = StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_focused),
                shape(surface, 12, focusRing, if (isTv) 3 else 2),
            )
            addState(
                intArrayOf(),
                shape(Color.TRANSPARENT, 12, Color.TRANSPARENT, 0),
            )
        }
        val row = row().apply {
            minimumHeight = dp(if (isTv) 68 else 60)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf(rippleColor), states, null)
            setOnClickListener { action() }
        }
        val content = column()
        content.addView(text(title, if (isTv) 17f else 14f, ink, true), params())
        val statusLine = row().apply {
            setPadding(0, dp(4), 0, 0)
        }
        val dot = View(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(muted)
            }
        }
        statusLine.addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)).apply {
            marginEnd = dp(7)
        })
        val state = text("", if (isTv) 14f else 12f, muted)
        statusLine.addView(state, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(statusLine, params())
        row.addView(content, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(text("›", if (isTv) 22f else 18f, muted).apply {
            setPadding(dp(10), 0, 0, 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        parent.addView(row, params(4))
        return SettingsRow(row, state, dot)
    }

    @Suppress("DEPRECATION")
    fun scroll(content: LinearLayout): ScrollView = ScrollView(activity).apply {
        if (!isTv) {
            isFocusableInTouchMode = true
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            requestFocus()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            activity.window.statusBarColor = page
            val flags = activity.window.decorView.systemUiVisibility
            activity.window.decorView.systemUiVisibility = if (isDark) {
                flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            } else {
                flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            activity.window.navigationBarColor = page
            val flags = activity.window.decorView.systemUiVisibility
            activity.window.decorView.systemUiVisibility = if (isDark) {
                flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            } else {
                flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
        }
        setBackgroundColor(page)
        isFillViewport = true
        if (isTv) isFocusable = false
        isVerticalScrollBarEnabled = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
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
}
