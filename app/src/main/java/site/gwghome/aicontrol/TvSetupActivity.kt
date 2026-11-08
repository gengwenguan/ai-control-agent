package site.gwghome.aicontrol

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import site.gwghome.aicontrol.tv.TvSetupManager
import site.gwghome.aicontrol.tv.TvSetupPhase
import site.gwghome.aicontrol.tv.TvGuardianPhase
import site.gwghome.aicontrol.tv.TvGuardianState
import java.util.Date

class TvSetupActivity : Activity() {
    private val ui by lazy { NativeUi(this) }
    private val handler = Handler(Looper.getMainLooper())
    private val manager by lazy { TvSetupManager.get(this) }
    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var statusText: TextView
    private lateinit var testButton: Button
    private lateinit var startButton: Button
    private lateinit var cancelButton: Button
    private lateinit var openButton: Button
    private lateinit var guardianSwitch: Switch
    private lateinit var guardianStatus: TextView
    private var helpExpanded = false
    private var updatingGuardianSwitch = false
    private val refresh = object : Runnable {
        override fun run() {
            updateState()
            handler.postDelayed(this, REFRESH_MILLIS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (DeviceProfile.detect(this).isTv) {
            finish()
            return
        }
        helpExpanded = savedInstanceState?.getBoolean("help_expanded", false) ?: false
        setContentView(buildContent())
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(refresh)
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        saveValidTarget()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("help_expanded", helpExpanded)
        super.onSaveInstanceState(outState)
    }

    private fun buildContent(): View {
        val saved = manager.savedTarget()
        val container = ui.column(20)
        container.addView(ui.button(getString(R.string.action_back)) { finish() },
            LinearLayout.LayoutParams(dp(72), ViewGroup.LayoutParams.WRAP_CONTENT))
        container.addView(ui.text(getString(R.string.tv_adb_title), 26f, NativeUi.INK, true), ui.params(16))
        container.addView(ui.text(getString(R.string.tv_adb_subtitle)), ui.params(6))

        val advice = ui.card(NativeUi.GREEN_SOFT)
        ui.title(advice, getString(R.string.tv_adb_recommend_title), getString(R.string.tv_adb_recommend_help))
        container.addView(advice, ui.params(20))

        val target = ui.card()
        ui.title(target, getString(R.string.tv_adb_target_title), getString(R.string.tv_adb_target_help))
        target.addView(ui.text(getString(R.string.tv_adb_host_label), 13f, NativeUi.INK, true), ui.params(16))
        hostInput = EditText(this).apply {
            hint = getString(R.string.tv_adb_host_hint)
            setText(saved.host)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            contentDescription = getString(R.string.tv_adb_host_label)
        }
        styleInput(hostInput)
        target.addView(hostInput, ui.params(6))
        target.addView(ui.text(getString(R.string.tv_adb_port_label), 13f, NativeUi.INK, true), ui.params(12))
        portInput = EditText(this).apply {
            hint = getString(R.string.tv_adb_port_hint)
            setText(saved.port.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
            contentDescription = getString(R.string.tv_adb_port_label)
        }
        styleInput(portInput)
        target.addView(portInput, ui.params(6))
        target.addView(ui.text(getString(R.string.tv_adb_first_authorization), 12f), ui.params(10))
        startButton = ui.button(getString(R.string.tv_adb_start), true) { runOperation(start = true) }
            .also { target.addView(it, ui.params(16)) }
        testButton = ui.button(getString(R.string.tv_adb_test)) { runOperation(start = false) }
            .also { target.addView(it, ui.params(8)) }
        statusText = ui.text("", 13f).apply {
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = ui.shape(NativeUi.SURFACE)
        }
        target.addView(statusText, ui.params(12))
        cancelButton = ui.button(getString(R.string.action_cancel)) { manager.cancel() }
            .also { target.addView(it, ui.params(8)) }
        openButton = ui.button(getString(R.string.tv_adb_open_web)) { openTvPage() }
            .also { target.addView(it, ui.params(8)) }
        container.addView(target, ui.params(14))

        val guardian = ui.card()
        ui.title(guardian, getString(R.string.tv_guardian_title), getString(R.string.tv_guardian_help))
        guardianSwitch = Switch(this).apply {
            text = getString(R.string.tv_guardian_switch)
            textSize = 14f
            setTextColor(NativeUi.INK)
            minimumHeight = dp(48)
            isChecked = manager.guardianEnabled()
            setOnCheckedChangeListener { _, enabled ->
                if (!updatingGuardianSwitch) updateGuardianEnabled(enabled)
            }
        }
        guardian.addView(guardianSwitch, ui.params(12))
        guardianStatus = ui.text("", 13f).apply {
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = ui.shape(NativeUi.SURFACE)
        }
        guardian.addView(guardianStatus, ui.params(8))
        container.addView(guardian, ui.params(14))

        val help = ui.card()
        val helpContent = ui.column().apply {
            addView(ui.text(getString(R.string.tv_adb_deployment_help)), ui.params(8))
            addView(ui.text(getString(R.string.tv_adb_intro), 13f), ui.params(12))
        }
        val helpToggle = ui.button("") {}
        fun updateHelp() {
            helpContent.visibility = if (helpExpanded) View.VISIBLE else View.GONE
            helpToggle.text = getString(if (helpExpanded) R.string.tv_adb_help_collapse else R.string.tv_adb_help_expand)
        }
        helpToggle.setOnClickListener {
            helpExpanded = !helpExpanded
            updateHelp()
        }
        help.addView(helpToggle, ui.params())
        help.addView(helpContent, ui.params())
        updateHelp()
        container.addView(help, ui.params(14))
        return ui.scroll(container)
    }

    private fun styleInput(input: EditText) {
        input.apply {
            textSize = 16f
            setTextColor(NativeUi.INK)
            setHintTextColor(NativeUi.MUTED)
            minimumHeight = dp(52)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), ui.shape(NativeUi.WHITE, 12, NativeUi.GREEN))
                addState(intArrayOf(), ui.shape(NativeUi.SURFACE))
            }
        }
    }

    private fun runOperation(start: Boolean) {
        val target = readTarget() ?: return
        try {
            val accepted = if (start) manager.start(target.first, target.second) else manager.test(target.first, target.second)
            if (!accepted) showMessage(getString(R.string.tv_adb_busy))
        } catch (error: IllegalArgumentException) {
            showMessage(error.message ?: getString(R.string.tv_adb_invalid_target))
        }
        updateState()
    }

    private fun updateState() {
        val state = manager.state
        val message = when (state.phase) {
            TvSetupPhase.IDLE -> getString(R.string.tv_adb_status_idle)
            TvSetupPhase.CONNECTING -> getString(R.string.tv_adb_status_connecting)
            TvSetupPhase.TESTING_SHELL -> getString(R.string.tv_adb_status_testing)
            TvSetupPhase.CHECKING_STORAGE -> getString(R.string.tv_adb_status_storage)
            TvSetupPhase.CHECKING_APK -> getString(R.string.tv_adb_status_apk)
            TvSetupPhase.UPLOADING_APK -> getString(R.string.tv_adb_status_uploading)
            TvSetupPhase.VERIFYING_APK -> getString(R.string.tv_adb_status_verifying_apk)
            TvSetupPhase.STOPPING_OLD_AGENT -> getString(R.string.tv_adb_status_stopping)
            TvSetupPhase.STARTING_AGENT -> getString(R.string.tv_adb_status_starting)
            TvSetupPhase.VERIFYING_SERVICE -> getString(R.string.tv_adb_status_verifying_service)
            TvSetupPhase.CANCELLED -> getString(R.string.tv_adb_status_cancelled)
            TvSetupPhase.SUCCESS -> getString(
                when (state.detail) {
                    "connection" -> R.string.tv_adb_status_connection_ok
                    "already_running" -> R.string.tv_adb_status_already_running
                    else -> R.string.tv_adb_status_success
                },
            )
            TvSetupPhase.ERROR -> getString(
                R.string.tv_adb_status_error,
                if (state.detail == "operation_timeout") getString(R.string.tv_adb_timeout) else state.detail.orEmpty(),
            )
        }
        if (statusText.text.toString() != message) statusText.text = message
        statusText.setTextColor(when (state.phase) {
            TvSetupPhase.SUCCESS -> NativeUi.GREEN
            TvSetupPhase.ERROR -> NativeUi.AMBER
            else -> NativeUi.MUTED
        })
        val guardian = manager.guardianState
        updatingGuardianSwitch = true
        guardianSwitch.isChecked = guardian.enabled
        updatingGuardianSwitch = false
        guardianSwitch.isEnabled = !state.running || guardian.enabled
        val guardianMessage = guardianMessage(guardian)
        if (guardianStatus.text.toString() != guardianMessage) guardianStatus.text = guardianMessage
        hostInput.isEnabled = !state.running && !guardian.enabled
        portInput.isEnabled = !state.running && !guardian.enabled
        testButton.isEnabled = !state.running
        startButton.isEnabled = !state.running
        cancelButton.isEnabled = state.running
        cancelButton.visibility = if (state.running) View.VISIBLE else View.GONE
        openButton.isEnabled = !state.running && hostInput.text.toString().isNotBlank()
    }

    private fun updateGuardianEnabled(enabled: Boolean) {
        if (enabled && readTarget() == null) {
            updatingGuardianSwitch = true
            guardianSwitch.isChecked = false
            updatingGuardianSwitch = false
            return
        }
        manager.setGuardianEnabled(enabled)
        updateState()
    }

    private fun guardianMessage(state: TvGuardianState): String {
        val headline = when (state.phase) {
            TvGuardianPhase.DISABLED -> getString(R.string.tv_guardian_status_disabled)
            TvGuardianPhase.STOPPED -> getString(R.string.tv_guardian_status_stopped)
            TvGuardianPhase.WAITING_FOR_TARGET -> getString(R.string.tv_guardian_status_waiting_target)
            TvGuardianPhase.CHECKING -> getString(R.string.tv_guardian_status_checking)
            TvGuardianPhase.HEALTHY -> getString(
                if (state.detail == "restored") {
                    R.string.tv_guardian_status_restored
                } else {
                    R.string.tv_guardian_status_healthy
                },
            )
            TvGuardianPhase.CONFIRMING_FAILURE -> getString(
                R.string.tv_guardian_status_confirming,
                state.consecutiveFailures,
                TvSetupManager.GUARDIAN_REQUIRED_FAILURES,
            )
            TvGuardianPhase.RECOVERING -> getString(R.string.tv_guardian_status_recovering)
            TvGuardianPhase.WAITING_RETRY -> getString(R.string.tv_guardian_status_retry)
        }
        return buildString {
            append(headline)
            state.lastCheckedAtMillis?.let {
                append('\n')
                append(getString(R.string.tv_guardian_last_check, formatTime(it)))
            }
            state.nextCheckAtMillis?.let {
                append('\n')
                append(getString(R.string.tv_guardian_next_check, formatTime(it)))
            }
            state.detail?.takeUnless { it == "restored" }?.let {
                append('\n')
                append(
                    getString(
                        R.string.tv_guardian_failure_detail,
                        if (it == "operation_timeout") getString(R.string.tv_adb_timeout) else it,
                    ),
                )
            }
        }
    }

    private fun formatTime(timestampMillis: Long): String =
        android.text.format.DateFormat.getTimeFormat(this).format(Date(timestampMillis))

    private fun readTarget(): Pair<String, Int>? {
        val host = hostInput.text.toString().trim()
        val port = portInput.text.toString().toIntOrNull()
        if (host.isBlank() || port == null || port !in 1..65535) {
            showMessage(getString(R.string.tv_adb_invalid_target))
            return null
        }
        manager.saveTarget(host, port)
        return host to port
    }

    private fun saveValidTarget() {
        val host = hostInput.text.toString().trim()
        val port = portInput.text.toString().toIntOrNull()
        if (port != null) manager.saveTarget(host, port)
    }

    private fun openTvPage() {
        val target = readTarget() ?: return
        val host = target.first.removeSurrounding("[", "]")
        val urlHost = if (host.contains(':')) "[$host]" else host
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://$urlHost:${TvSetupManager.TV_HTTP_PORT}/")))
        } catch (_: ActivityNotFoundException) {
            showMessage(getString(R.string.tv_adb_browser_unavailable))
        }
    }

    private fun showMessage(message: String) {
        AlertDialog.Builder(this).setMessage(message).setPositiveButton(android.R.string.ok, null).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val REFRESH_MILLIS = 500L
    }
}
