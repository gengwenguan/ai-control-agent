package site.gwghome.aicontrol

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import site.gwghome.aicontrol.tv.TvGuardianPhase
import site.gwghome.aicontrol.tv.TvGuardianState
import site.gwghome.aicontrol.tv.TvSetupManager
import site.gwghome.aicontrol.tv.TvSetupPhase
import java.util.Date

class TvSetupActivity : Activity() {
    private val ui by lazy { NativeUi(this) }
    private val handler = Handler(Looper.getMainLooper())
    private val manager by lazy { TvSetupManager.get(this) }
    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var lockedHint: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var testButton: Button
    private lateinit var startButton: Button
    private lateinit var cancelButton: Button
    private lateinit var openButton: Button
    private lateinit var copyUrlButton: Button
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
        val container = ui.column(18)
        container.addView(ui.topBar(getString(R.string.tv_adb_title)) { finish() }, ui.params())
        container.addView(ui.text(getString(R.string.tv_adb_subtitle), 13f, ui.muted), ui.params(6))

        val advice = ui.card(ui.accentSoft, ui.accent)
        advice.addView(ui.text(getString(R.string.tv_adb_recommend_title), 15f, ui.accent, true), ui.params())
        advice.addView(ui.text(getString(R.string.tv_adb_recommend_help), 13f, ui.ink), ui.params(4))
        container.addView(advice, ui.params(14))

        val target = ui.card()
        ui.title(target, getString(R.string.tv_adb_target_title), getString(R.string.tv_adb_target_help))
        target.addView(ui.text(getString(R.string.tv_adb_host_label), 13f, ui.ink, true), ui.params(14))
        hostInput = EditText(this).apply {
            hint = getString(R.string.tv_adb_host_hint)
            setText(saved.host)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            contentDescription = getString(R.string.tv_adb_host_label)
        }
        styleInput(hostInput)
        target.addView(hostInput, ui.params(6))
        target.addView(ui.text(getString(R.string.tv_adb_port_label), 13f, ui.ink, true), ui.params(12))
        portInput = EditText(this).apply {
            hint = getString(R.string.tv_adb_port_hint)
            setText(saved.port.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
            contentDescription = getString(R.string.tv_adb_port_label)
        }
        styleInput(portInput)
        target.addView(portInput, ui.params(6))
        lockedHint = ui.text(getString(R.string.tv_guardian_locked_hint), 12f, ui.amber).apply {
            visibility = View.GONE
        }
        target.addView(lockedHint, ui.params(8))
        target.addView(ui.text(getString(R.string.tv_adb_first_authorization), 12f, ui.muted), ui.params(8))

        startButton = ui.button(getString(R.string.tv_adb_start), primary = true) { runOperation(start = true) }
            .also { target.addView(it, ui.params(14)) }
        testButton = ui.button(getString(R.string.tv_adb_test)) { runOperation(start = false) }
            .also { target.addView(it, ui.params(8)) }

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        target.addView(progressBar, ui.params(12))

        statusText = ui.text("", 13f, ui.muted).apply {
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = ui.shape(ui.surface, 10, ui.border, 1)
        }
        target.addView(statusText, ui.params(8))
        cancelButton = ui.button(getString(R.string.action_cancel), danger = true) { manager.cancel() }
            .also { target.addView(it, ui.params(8)) }
        val tvUrlRow = ui.row()
        openButton = ui.compactButton(getString(R.string.tv_adb_open_web)) { openTvPage() }.also {
            tvUrlRow.addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        }
        copyUrlButton = ui.compactButton(getString(R.string.tv_adb_copy_url)) { copyTvPageUrl() }.also {
            tvUrlRow.addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        }
        target.addView(tvUrlRow, ui.params(10))
        container.addView(target, ui.params(12))

        val guardian = ui.card()
        ui.title(guardian, getString(R.string.tv_guardian_title), getString(R.string.tv_guardian_help))
        guardianSwitch = Switch(this).apply {
            text = getString(R.string.tv_guardian_switch)
            textSize = 14f
            setTextColor(ui.ink)
            minimumHeight = dp(48)
            isChecked = manager.guardianEnabled()
            setOnCheckedChangeListener { _, enabled ->
                if (!updatingGuardianSwitch) updateGuardianEnabled(enabled)
            }
        }
        guardian.addView(guardianSwitch, ui.params(10))
        guardianStatus = ui.text("", 13f, ui.muted).apply {
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = ui.shape(ui.surface, 10, ui.border, 1)
        }
        guardian.addView(guardianStatus, ui.params(8))
        container.addView(guardian, ui.params(12))

        val help = ui.card()
        val helpContent = ui.column().apply {
            addView(ui.text(getString(R.string.tv_adb_deployment_help), 13f, ui.muted), ui.params(8))
            addView(ui.text(getString(R.string.tv_adb_intro), 13f, ui.muted), ui.params(10))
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
        container.addView(help, ui.params(12))
        return ui.scroll(container)
    }

    private fun styleInput(input: EditText) {
        input.apply {
            textSize = 15f
            setTextColor(ui.ink)
            setHintTextColor(ui.muted)
            minimumHeight = dp(50)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), ui.shape(ui.cardBg, 10, ui.accent, 2))
                addState(intArrayOf(), ui.shape(ui.surface, 10, ui.border, 1))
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
        statusText.setTextColor(
            when (state.phase) {
                TvSetupPhase.SUCCESS -> ui.accent
                TvSetupPhase.ERROR -> ui.amber
                else -> ui.muted
            },
        )
        progressBar.visibility = if (state.running) View.VISIBLE else View.GONE
        val guardian = manager.guardianState
        updatingGuardianSwitch = true
        guardianSwitch.isChecked = guardian.enabled
        updatingGuardianSwitch = false
        guardianSwitch.isEnabled = !state.running || guardian.enabled
        val guardianMessage = guardianMessage(guardian)
        if (guardianStatus.text.toString() != guardianMessage) guardianStatus.text = guardianMessage
        val hasTarget = hostInput.text.toString().isNotBlank()
        hostInput.isEnabled = !state.running && !guardian.enabled
        portInput.isEnabled = !state.running && !guardian.enabled
        lockedHint.visibility = if (guardian.enabled && !state.running) View.VISIBLE else View.GONE
        testButton.isEnabled = !state.running
        startButton.isEnabled = !state.running
        cancelButton.isEnabled = state.running
        cancelButton.visibility = if (state.running) View.VISIBLE else View.GONE
        openButton.isEnabled = !state.running && hasTarget
        copyUrlButton.isEnabled = hasTarget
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
                if (state.detail == "restored") R.string.tv_guardian_status_restored
                else R.string.tv_guardian_status_healthy,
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

    private fun tvControlUrl(): String? {
        val raw = hostInput.text.toString().trim()
        if (raw.isBlank()) return null
        val host = raw.removeSurrounding("[", "]")
        val urlHost = if (host.contains(':')) "[$host]" else host
        return "http://$urlHost:${TvSetupManager.TV_HTTP_PORT}/"
    }

    private fun copyTvPageUrl() {
        val url = tvControlUrl() ?: return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(getString(R.string.control_address_clip_label), url))
        Toast.makeText(this, getString(R.string.home_address_copied), Toast.LENGTH_SHORT).show()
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
