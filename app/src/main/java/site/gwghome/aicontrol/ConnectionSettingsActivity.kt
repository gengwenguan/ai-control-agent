package site.gwghome.aicontrol

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.method.HideReturnsTransformationMethod
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import site.gwghome.aicontrol.certificates.CertificateProblem
import site.gwghome.aicontrol.certificates.CertificateSettings
import site.gwghome.aicontrol.certificates.DeviceCertificates
import site.gwghome.aicontrol.server.HubRoomSettings
import site.gwghome.aicontrol.server.PairingPayload

/** Native configuration. Only the separate controller token is included in a room sharing URL. */
class ConnectionSettingsActivity : Activity() {
    private val ui by lazy { NativeUi(this) }
    private val certificates by lazy { DeviceCertificates.get(this) }
    private val handler = Handler(Looper.getMainLooper())
    private val fields = mutableListOf<Pair<EditText, String>>()
    private lateinit var status: TextView
    private lateinit var saveButton: Button
    private var domainSuffix: TextView? = null
    private var removeButton: Button? = null
    private var saving = false
    private val isHub get() = intent.getStringExtra(EXTRA_KIND) == HUB
    private val refresh = object : Runnable {
        override fun run() {
            val next = if (isHub) hubStatus(this@ConnectionSettingsActivity, HubRoomSettings.load(this@ConnectionSettingsActivity))
                else certificateStatus(this@ConnectionSettingsActivity, certificates)
            if (status.text.toString() != next) status.text = next
            domainSuffix?.let {
                val base = certificates.status.baseDomain
                val suffix = if (base.isEmpty()) getString(R.string.certificate_suffix_pending)
                    else getString(R.string.certificate_suffix, base)
                if (it.text.toString() != suffix) it.text = suffix
            }
            handler.postDelayed(this, 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isHub && !BuildConfig.MOQ_ENABLED) {
            finish()
            return
        }
        val page = ui.column(18)
        page.addView(
            ui.topBar(getString(if (isHub) R.string.hub_room_configure else R.string.certificate_configure)) {
                requestBack()
            },
            ui.params(),
        )
        val form = ui.card()
        form.addView(
            ui.text(getString(if (isHub) R.string.hub_room_help else R.string.certificate_help), 13f, ui.muted),
            ui.params(),
        )
        status = ui.text("", 13f, ui.ink).also { form.addView(it, ui.params(10)) }
        if (isHub) buildHub(form) else buildHttps(form)
        page.addView(form, ui.params(12))
        setContentView(ui.scroll(page))
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            ) { requestBack() }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::status.isInitialized) handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    @Deprecated("Uses the platform back action on Android 5.1+")
    override fun onBackPressed() = requestBack()

    private fun requestBack() {
        if (saving) return
        if (fields.none { (view, initial) -> view.text.toString() != initial }) {
            finish()
            return
        }
        AlertDialog.Builder(this).setTitle(R.string.home_unsaved_title).setMessage(R.string.home_unsaved_help)
            .setNegativeButton(R.string.home_keep_editing, null)
            .setPositiveButton(R.string.home_discard) { _, _ -> finish() }.show()
    }

    private fun inputBackground(): StateListDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), ui.shape(ui.cardBg, 10, ui.accent, 2))
        addState(intArrayOf(), ui.shape(ui.surface, 10, ui.border, 1))
    }

    private fun input(
        parent: LinearLayout,
        id: Int,
        label: Int,
        hint: Int,
        value: String = "",
        secret: Boolean = false,
    ): EditText {
        val title = ui.text(getString(label), 13f, ui.ink, true)
        title.labelFor = id
        parent.addView(title, ui.params(14))
        val view = EditText(this).apply {
            this.id = id
            setText(value)
            setHint(hint)
            inputType = InputType.TYPE_CLASS_TEXT or if (secret) {
                InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_TEXT_VARIATION_URI
            }
            if (secret) transformationMethod = PasswordTransformationMethod.getInstance()
            setSingleLine(true)
            textSize = 14f
            setTextColor(ui.ink)
            setHintTextColor(ui.muted)
            setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12))
            background = inputBackground()
            if (Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        fields.add(view to value)
        if (secret) {
            val row = ui.row()
            row.addView(view, LinearLayout.LayoutParams(0, -2, 1f))
            var visible = false
            lateinit var toggle: Button
            toggle = ui.compactButton(getString(R.string.password_show)) {
                visible = !visible
                val cursor = view.selectionStart.coerceAtLeast(0)
                view.transformationMethod = if (visible) {
                    HideReturnsTransformationMethod.getInstance()
                } else {
                    PasswordTransformationMethod.getInstance()
                }
                toggle.text = getString(if (visible) R.string.password_hide else R.string.password_show)
                view.setSelection(minOf(cursor, view.text.length))
            }
            row.addView(toggle, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(8) })
            parent.addView(row, ui.params(6))
        } else {
            parent.addView(view, ui.params(6))
        }
        return view
    }

    private fun fieldError(field: EditText, message: Int) {
        field.error = getString(message)
        field.requestFocus()
    }

    private fun clearErrors() = fields.forEach { (field, _) -> field.error = null }

    private fun buildHttps(form: LinearLayout) {
        val saved = certificates.settings
        val address = input(
            form, R.id.connection_address, R.string.certificate_hub_label,
            R.string.certificate_hub_hint, saved.hubUrl,
        )
        val token = input(
            form, R.id.connection_token, R.string.certificate_token_label,
            if (saved.token.isEmpty()) R.string.certificate_token_hint else R.string.certificate_token_saved,
            secret = true,
        )
        val label = input(
            form, R.id.connection_name, R.string.certificate_subdomain_label,
            R.string.certificate_subdomain_hint, saved.subdomain,
        )
        domainSuffix = ui.text("", 12f, ui.muted).also { form.addView(it, ui.params(8)) }
        form.addView(ui.text(getString(R.string.home_token_scope), 12f, ui.muted), ui.params(8))
        saveButton = ui.button(getString(R.string.certificate_save), primary = true) {
            clearErrors()
            if (address.text.isBlank()) {
                fieldError(address, R.string.certificate_invalid_hub)
                return@button
            }
            val raw = CertificateSettings(address.text.toString(), token.text.toString(), label.text.toString())
            val previous = saved.token.takeIf { saved.hubUrl == raw.hubUrl.trim().trimEnd('/') }.orEmpty()
            val next = try {
                raw.validated(previous)
            } catch (error: CertificateProblem) {
                when (error.code) {
                    "invalid_hub_url" -> fieldError(address, R.string.certificate_invalid_hub)
                    "invalid_subdomain" -> fieldError(label, R.string.certificate_invalid_subdomain)
                    else -> fieldError(token, R.string.certificate_invalid_token)
                }
                return@button
            }
            saveCertificate(next)
        }.also { form.addView(it, ui.params(18)) }
        if (saved.enabled) {
            removeButton = ui.button(getString(R.string.certificate_disable), danger = true) {
                confirm(R.string.certificate_disable, R.string.home_https_disable_help) {
                    saveCertificate(CertificateSettings())
                }
            }.also { form.addView(it, ui.params(8)) }
        }
    }

    private fun saveCertificate(settings: CertificateSettings) {
        saving = true
        saveButton.isEnabled = false
        removeButton?.isEnabled = false
        certificates.configure(settings) { error ->
            if (isFinishing || isDestroyed) return@configure
            saving = false
            saveButton.isEnabled = true
            removeButton?.isEnabled = true
            if (error == null) savedAndFinish(settings.enabled)
            else AlertDialog.Builder(this).setMessage(R.string.certificate_save_failed)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun buildHub(form: LinearLayout) {
        val saved = HubRoomSettings.load(this)
        lateinit var address: EditText
        lateinit var room: EditText
        lateinit var token: EditText
        lateinit var origin: EditText
        lateinit var controllerToken: EditText

        fun applyPairing(payload: PairingPayload) {
            clearErrors()
            payload.address?.let { address.setText(it) }
            payload.room?.let { room.setText(it) }
            payload.token?.let { token.setText(it) }
            payload.controlOrigin?.let { origin.setText(it) }
            payload.controllerToken?.let { controllerToken.setText(it) }
            Toast.makeText(this, getString(R.string.hub_paste_applied), Toast.LENGTH_SHORT).show()
        }

        fun promptPastePairing() {
            val container = ui.column(18)
            val inputBox = EditText(this).apply {
                hint = getString(R.string.hub_paste_dialog_hint)
                minLines = 3
                maxLines = 6
                textSize = 13f
                setTextColor(ui.ink)
                setHintTextColor(ui.muted)
                setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
                background = inputBackground()
            }
            container.addView(inputBox, ui.params())
            AlertDialog.Builder(this)
                .setTitle(R.string.hub_paste_dialog_title)
                .setView(container)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.hub_paste_dialog_apply) { _, _ ->
                    val parsed = HubRoomSettings.parsePairingPayload(inputBox.text.toString())
                    if (parsed != null) applyPairing(parsed)
                    else Toast.makeText(this, getString(R.string.hub_paste_invalid), Toast.LENGTH_LONG).show()
                }
                .show()
        }

        form.addView(
            ui.button(getString(R.string.hub_paste_pairing)) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clipText = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
                val parsed = HubRoomSettings.parsePairingPayload(clipText)
                if (parsed != null) applyPairing(parsed) else promptPastePairing()
            },
            ui.params(12),
        )

        address = input(
            form, R.id.connection_address, R.string.home_hub_device_address,
            R.string.hub_room_address, saved?.address.orEmpty(),
        )
        room = input(
            form, R.id.connection_name, R.string.hub_room_id,
            R.string.home_room_hint, saved?.room.orEmpty(),
        )
        token = input(
            form, R.id.connection_token, R.string.hub_room_token,
            if (saved == null) R.string.hub_room_token else R.string.hub_room_token_saved,
            secret = true,
        )
        origin = input(
            form, R.id.connection_origin, R.string.hub_room_control_address,
            R.string.certificate_hub_hint, saved?.controlOrigin.orEmpty(),
        )
        controllerToken = input(
            form, R.id.connection_controller_token, R.string.hub_room_controller_token,
            if (saved?.controllerToken.isNullOrEmpty()) R.string.hub_room_controller_token_hint
            else R.string.hub_room_controller_token_saved,
            secret = true,
        )
        form.addView(ui.text(getString(R.string.hub_room_control_address_help), 12f, ui.muted), ui.params(8))
        form.addView(ui.text(getString(R.string.home_hub_token_scope), 12f, ui.muted), ui.params(8))
        saveButton = ui.button(getString(R.string.hub_room_connect), primary = true) {
            clearErrors()
            val newAddress = address.text.toString().trim()
            val newRoom = room.text.toString().trim()
            val secret = token.text.toString().ifBlank {
                saved?.takeIf { it.address == newAddress && it.room == newRoom }?.token.orEmpty()
            }
            val controlOrigin = origin.text.toString()
            val shareToken = controllerToken.text.toString().ifBlank {
                saved?.retainedControllerToken(newAddress, newRoom, controlOrigin).orEmpty()
            }
            when (HubRoomSettings.invalidField(newAddress, newRoom, secret, controlOrigin, shareToken)) {
                HubRoomSettings.Field.ADDRESS -> fieldError(address, R.string.home_hub_address_invalid)
                HubRoomSettings.Field.ROOM -> fieldError(room, R.string.home_hub_room_invalid)
                HubRoomSettings.Field.TOKEN -> fieldError(token, R.string.home_hub_token_invalid)
                HubRoomSettings.Field.CONTROL_ORIGIN -> fieldError(origin, R.string.hub_room_control_address_invalid)
                HubRoomSettings.Field.CONTROLLER_TOKEN -> fieldError(controllerToken, R.string.hub_room_controller_token_invalid)
                null -> {
                    requireNotNull(HubRoomSettings.parse(newAddress, newRoom, secret, controlOrigin, shareToken)).save(this)
                    reconnectHub()
                    savedAndFinish(true)
                }
            }
        }.also { form.addView(it, ui.params(18)) }
        if (saved != null) {
            removeButton = ui.button(getString(R.string.hub_room_disable), danger = true) {
                confirm(R.string.hub_room_disable, R.string.home_hub_clear_help) {
                    HubRoomSettings.clear(this)
                    reconnectHub()
                    savedAndFinish(false)
                }
            }.also { form.addView(it, ui.params(8)) }
        }
    }

    private fun reconnectHub() {
        val intent = Intent(this, RemoteControlService::class.java).setAction(RemoteControlService.ACTION_START_SERVER)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
    }

    private fun confirm(title: Int, message: Int, action: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.home_confirm) { _, _ -> action() }.show()
    }

    private fun savedAndFinish(enabled: Boolean) {
        Toast.makeText(
            this,
            getString(if (enabled) R.string.home_connection_saved else R.string.home_connection_disabled),
            Toast.LENGTH_LONG,
        ).show()
        finish()
    }

    companion object {
        const val EXTRA_KIND = "kind"
        const val HTTPS = "https"
        const val HUB = "hub"

        internal fun certificateStatus(context: Context, certificates: DeviceCertificates): String {
            val status = certificates.status
            val active = certificates.activeControlUrl != null
            val stage = context.getString(
                when {
                    !certificates.settings.enabled -> R.string.certificate_idle
                    !RemoteControlService.isRunning -> R.string.certificate_waiting_service
                    status.state == "authorization_required" -> R.string.certificate_authorization_required
                    status.state == "waiting_network" -> R.string.certificate_waiting_network
                    status.state == "error" -> R.string.certificate_error
                    active && status.state == "ready" -> R.string.certificate_ready
                    else -> R.string.certificate_pending
                },
            )
            val primary = if (active && status.state != "ready") {
                context.getString(R.string.certificate_existing_active, stage)
            } else {
                stage
            }
            val management = status.managementError?.let {
                val retry = if (status.retryAtEpoch > 0) {
                    java.text.DateFormat.getDateTimeInstance().format(java.util.Date(status.retryAtEpoch * 1000))
                } else {
                    context.getString(R.string.certificate_retry_pending)
                }
                context.getString(R.string.certificate_management_error, it, retry)
            }
            return listOfNotNull(primary, management).joinToString("\n")
        }

        internal fun hubStatus(context: Context, settings: HubRoomSettings?): String {
            if (settings == null) return context.getString(R.string.hub_room_disabled)
            val phase = RemoteControlService.hubPhase(settings)
            val status = context.getString(
                when {
                    !RemoteControlService.isRunning -> R.string.home_hub_service_stopped
                    phase == "online" -> R.string.hub_room_online
                    phase == "tls_failed" -> R.string.home_hub_tls_failed
                    phase == "connect_failed" -> R.string.home_hub_connect_failed
                    phase == "room_failed" || phase == "command_failed" -> R.string.home_hub_room_failed
                    phase == "disconnected" -> R.string.home_hub_disconnected
                    else -> R.string.hub_room_connecting
                },
            )
            return context.getString(R.string.hub_room_status, settings.room, status)
        }
    }
}
