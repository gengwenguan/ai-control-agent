package site.gwghome.aicontrol

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import site.gwghome.aicontrol.certificates.DeviceCertificates
import site.gwghome.aicontrol.control.AccessibilityBridge
import site.gwghome.aicontrol.server.HubRoomSettings
import site.gwghome.aicontrol.tv.TvSetupManager

class MainActivity : Activity() {
    private val profile by lazy { DeviceProfile.detect(this) }
    private val ui by lazy { NativeUi(this) }
    private val certificates by lazy { DeviceCertificates.get(this) }
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var statusText: TextView
    private lateinit var statusDetail: TextView
    private lateinit var statusAction: Button
    private lateinit var lanAddress: TextView
    private lateinit var copyLan: Button
    private lateinit var accessibilityRow: NativeUi.SettingsRow
    private lateinit var captureRow: NativeUi.SettingsRow
    private var audioRow: NativeUi.SettingsRow? = null
    private var batteryRow: NativeUi.SettingsRow? = null
    private var notificationRow: NativeUi.SettingsRow? = null
    private var tvRow: NativeUi.SettingsRow? = null
    private var certificateStatus: TextView? = null
    private var certificateAddress: TextView? = null
    private var certificateCopy: Button? = null
    private var certificateConfigure: Button? = null
    private var hubStatus: TextView? = null
    private var hubAddress: TextView? = null
    private var hubCopy: Button? = null
    private var hubConfigure: Button? = null
    private var hubDetails: Button? = null
    private var lanUrls = emptyList<String>()
    private var ipv6Urls = emptyList<String>()
    private val refreshStatus = object : Runnable {
        override fun run() {
            updateStatus()
            handler.postDelayed(this, 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildContent())
        if (profile.isTv && Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2001)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!profile.isTv && !RemoteControlService.isRunning) startControlService()
        handler.removeCallbacks(refreshStatus)
        handler.post(refreshStatus)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshStatus)
        super.onPause()
    }

    private fun buildContent(): View {
        val page = ui.column().apply {
            setPadding(ui.dp(if (profile.isTv) 48 else 20), ui.dp(16),
                ui.dp(if (profile.isTv) 48 else 20), ui.dp(24))
        }
        page.addView(ui.text(getString(if (profile.isTv) R.string.tv_app_name else R.string.app_name),
            22f, NativeUi.INK, true), ui.params())
        page.addView(ui.text(getString(R.string.home_device_role), 13f), ui.params(4))

        val status = ui.card()
        statusText = ui.text("", 18f, NativeUi.INK, true)
        statusDetail = ui.text("", 13f)
        statusAction = ui.button("", true) {
            when {
                !RemoteControlService.isRunning -> startControlService()
                !AccessibilityBridge.isConnected -> showAccessibilityDisclosure()
                else -> requestScreenCapture()
            }
        }
        status.addView(statusText, ui.params())
        status.addView(statusDetail, ui.params(6))
        status.addView(statusAction, ui.params(10))
        page.addView(status, ui.params(12))
        if (profile.isTv) {
            status.addView(ui.button(getString(R.string.button_stop_control)) {
                startService(Intent(this, RemoteControlService::class.java).setAction(RemoteControlService.ACTION_STOP))
            }, ui.params(8))
        }

        page.addView(ui.text(getString(if (profile.isTv) R.string.home_connect_tv else R.string.home_connect_title),
            18f, NativeUi.INK, true), ui.params(20))
        val lan = ui.card()
        ui.title(lan, getString(R.string.home_same_network), getString(R.string.home_same_network_help))
        lanAddress = addressView(lan)
        copyLan = ui.button(getString(R.string.button_copy_lan_address), true) {
            chooseAddress(lanUrls, false)
        }.also { lan.addView(it, ui.params(10)) }
        page.addView(lan, ui.params(10))
        if (!profile.isTv) {
            addCertificateCard(page)
            if (BuildConfig.MOQ_ENABLED) addHubCard(page)
        }

        val permissions = ui.card()
        ui.title(permissions, getString(R.string.home_permissions_title))
        accessibilityRow = ui.settingsRow(permissions, getString(R.string.home_control_permission)) {
            showAccessibilityDisclosure()
        }
        captureRow = ui.settingsRow(permissions, getString(R.string.setup_capture_title)) {
            explain(R.string.setup_capture_title, R.string.setup_capture_help, R.string.button_start_capture) {
                requestScreenCapture()
            }
        }
        if (!profile.isTv) {
            audioRow = ui.settingsRow(permissions, getString(R.string.optional_audio)) {
                if (Build.VERSION.SDK_INT >= 29) {
                    explain(R.string.optional_audio, R.string.home_audio_help, R.string.home_audio_grant) {
                        requestPlaybackAudio()
                    }
                } else showUnavailable(getString(R.string.home_audio_unsupported))
            }
            batteryRow = ui.settingsRow(permissions, getString(R.string.home_background_title)) {
                explain(R.string.home_background_title, R.string.setup_battery_help, R.string.home_open_settings) {
                    openBatterySettings()
                }
            }
            notificationRow = ui.settingsRow(permissions, getString(R.string.optional_notifications)) {
                openNotificationSettings()
            }
            ui.settingsRow(permissions, getString(R.string.home_vendor_title)).apply {
                update(getString(R.string.home_vendor_pending))
                view.setOnClickListener {
                    explain(R.string.home_vendor_title, R.string.setup_vendor_help, R.string.button_app_settings) {
                        openAppSettings()
                    }
                }
            }
        }
        page.addView(permissions, ui.params(14))

        val tools = ui.card()
        ui.title(tools, getString(R.string.home_more_tools))
        ui.settingsRow(tools, getString(R.string.home_ai_title)) { showAiGuide() }
            .update(getString(R.string.home_ai_help))
        ui.settingsRow(tools, getString(R.string.home_network_details)) { showNetworkDetails() }
            .update(getString(R.string.home_network_details_help))
        if (!profile.isTv) {
            tvRow = ui.settingsRow(tools, getString(R.string.setup_tv_title)) {
                startActivity(Intent(this, TvSetupActivity::class.java))
            }
        }
        page.addView(tools, ui.params(14))
        return ui.scroll(page)
    }

    private fun addressView(parent: LinearLayout): TextView = ui.text("", 13f, NativeUi.INK).apply {
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
        background = ui.shape(NativeUi.SURFACE, 10)
    }.also { parent.addView(it, ui.params(10)) }

    private fun openConnectionSettings(kind: String) {
        startActivity(Intent(this, ConnectionSettingsActivity::class.java)
            .putExtra(ConnectionSettingsActivity.EXTRA_KIND, kind))
    }

    private fun addCertificateCard(page: LinearLayout) {
        val card = ui.card()
        ui.title(card, getString(R.string.certificate_title), getString(R.string.certificate_card_help))
        certificateStatus = ui.text("", 13f).also { card.addView(it, ui.params(8)) }
        certificateAddress = addressView(card)
        certificateCopy = ui.button(getString(R.string.certificate_copy), true) {
            copyAddress(certificates.activeControlUrl)
        }.also { card.addView(it, ui.params(10)) }
        certificateConfigure = ui.button(getString(R.string.certificate_configure)) {
            openConnectionSettings(ConnectionSettingsActivity.HTTPS)
        }.also { card.addView(it, ui.params(8)) }
        page.addView(card, ui.params(12))
    }

    private fun addHubCard(page: LinearLayout) {
        val card = ui.card()
        ui.title(card, getString(R.string.hub_room_title), getString(R.string.home_hub_help))
        hubStatus = ui.text("", 13f).also { card.addView(it, ui.params(8)) }
        hubAddress = addressView(card).apply { id = R.id.hub_control_url }
        hubCopy = ui.button(getString(R.string.hub_room_copy_control_url), true) {
            copyAddress(HubRoomSettings.load(this)?.controlUrl)
        }.also { card.addView(it, ui.params(10)) }
        hubConfigure = ui.button(getString(R.string.hub_room_configure)) {
            openConnectionSettings(ConnectionSettingsActivity.HUB)
        }.also { card.addView(it, ui.params(10)) }
        hubDetails = ui.button(getString(R.string.home_hub_api)) { showHubApi() }
            .also { card.addView(it, ui.params(8)) }
        page.addView(card, ui.params(12))
    }

    private fun updateStatus() {
        val connected = AccessibilityBridge.isConnected
        val running = RemoteControlService.isRunning
        val capture = RemoteControlService.captureStatus
        val projection = capture?.mediaProjectionActive == true
        val screenshot = capture?.captureAvailable == true
        statusText.updateText(getString(when {
            !running -> R.string.home_service_stopped
            !connected -> R.string.home_needs_accessibility
            else -> R.string.home_service_running
        }))
        statusDetail.updateText(getString(when {
            !running -> if (profile.isTv) R.string.home_tv_service_help else R.string.home_service_help
            !connected -> R.string.home_accessibility_help
            projection -> R.string.home_ready_projection
            screenshot -> R.string.home_ready_screenshot
            else -> R.string.home_ready_no_picture
        }))
        statusAction.visibility = if (!running || !connected || !screenshot) View.VISIBLE else View.GONE
        statusAction.updateText(getString(when {
            !running -> R.string.button_start_server
            !connected -> R.string.button_enable_accessibility
            else -> R.string.button_start_capture
        }))
        accessibilityRow.update(getString(if (connected) R.string.home_control_allowed else R.string.home_control_pending), connected)
        captureRow.update(getString(when {
            projection -> R.string.home_picture_video
            screenshot -> R.string.home_picture_screenshot
            else -> R.string.home_picture_pending
        }), projection || screenshot)
        val audioAllowed = Build.VERSION.SDK_INT >= 29 &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        audioRow?.update(getString(when {
            Build.VERSION.SDK_INT < 29 -> R.string.home_audio_unsupported
            !audioAllowed -> R.string.home_audio_pending
            !projection -> R.string.home_audio_needs_capture
            else -> R.string.home_audio_allowed
        }), audioAllowed && projection)
        batteryRow?.update(getString(when (batteryExempt()) {
            true -> if (Build.VERSION.SDK_INT < 23) R.string.setup_battery_not_required else R.string.setup_battery_allowed
            false -> R.string.home_battery_pending
            null -> R.string.home_battery_unknown
        }), batteryExempt())
        val notifications = notificationsEnabled()
        notificationRow?.update(getString(when (notifications) {
            true -> R.string.optional_allowed
            false -> R.string.optional_not_allowed
            null -> R.string.optional_unknown
        }), notifications)
        tvRow?.update(getString(if (TvSetupManager.get(this).guardianState.enabled)
            R.string.home_tv_guardian_on else R.string.home_tv_tools))

        val (lan, ipv6) = localDeviceUrls()
        lanUrls = lan
        ipv6Urls = ipv6
        lanAddress.updateText(lan.ifEmpty { listOf(getString(R.string.lan_access_unavailable)) }.joinToString("\n"))
        copyLan.isEnabled = lan.isNotEmpty() && running
        val active = certificates.activeControlUrl
        certificateStatus?.updateText(ConnectionSettingsActivity.certificateStatus(this, certificates))
        certificateAddress?.apply {
            updateText(active.orEmpty())
            visibility = if (active != null) View.VISIBLE else View.GONE
        }
        certificateCopy?.visibility = if (active != null) View.VISIBLE else View.GONE
        certificateConfigure?.updateText(getString(if (certificates.settings.enabled)
            R.string.home_edit_connection else R.string.certificate_configure))
        val room = HubRoomSettings.load(this)
        hubStatus?.updateText(ConnectionSettingsActivity.hubStatus(this, room))
        hubAddress?.apply {
            visibility = if (room == null) View.GONE else View.VISIBLE
            updateText(room?.controlUrl ?: getString(R.string.hub_room_share_missing))
        }
        hubCopy?.visibility = if (room?.controlUrl == null) View.GONE else View.VISIBLE
        hubConfigure?.updateText(getString(if (room == null) R.string.hub_room_configure else R.string.home_edit_connection))
        hubDetails?.visibility = if (room == null) View.GONE else View.VISIBLE
    }

    private fun showHubApi() {
        val room = HubRoomSettings.load(this) ?: return
        val url = room.roomStatusUrl
        val content = ui.column(20)
        content.addView(ui.text(getString(R.string.home_hub_api_help)), ui.params())
        content.addView(ui.text(ConnectionSettingsActivity.hubStatus(this, room), 13f), ui.params(10))
        if (url != null) addressView(content).text = url
        else content.addView(ui.text(getString(R.string.hub_room_control_address_missing)), ui.params(10))
        AlertDialog.Builder(this).setTitle(R.string.home_hub_api).setView(content)
            .setNegativeButton(R.string.action_back, null)
            .apply {
                if (url != null) setPositiveButton(R.string.hub_room_copy_url) { _, _ -> copyAddress(url) }
            }.show()
    }

    private fun showAiGuide() {
        val urls = (listOfNotNull(certificates.activeControlUrl) + lanUrls + ipv6Urls).distinct()
        if (urls.isEmpty()) {
            showUnavailable(getString(R.string.lan_access_unavailable))
            return
        }
        AlertDialog.Builder(this).setTitle(R.string.home_ai_title)
            .setMessage(getString(R.string.home_ai_guide_help))
            .setPositiveButton(R.string.button_copy_ai_guide_address) { _, _ -> chooseAddress(urls, true) }
            .setNegativeButton(R.string.action_cancel, null).show()
    }

    private fun showNetworkDetails() {
        val text = getString(R.string.home_network_status,
            if (RemoteControlService.isRunning) getString(R.string.state_running) else getString(R.string.state_stopped),
            ipv6Urls.joinToString("\n").ifEmpty { getString(R.string.home_no_ipv6) })
        AlertDialog.Builder(this).setTitle(R.string.home_network_details).setMessage(text)
            .setNegativeButton(R.string.action_back, null)
            .apply {
                if (ipv6Urls.isNotEmpty()) setPositiveButton(R.string.button_copy_ipv6_address) { _, _ ->
                    chooseAddress(ipv6Urls, false)
                }
            }.show()
    }

    private fun chooseAddress(urls: List<String>, guide: Boolean) {
        if (urls.size == 1) copyAddress(urls.first(), guide)
        else if (urls.isNotEmpty()) AlertDialog.Builder(this).setTitle(R.string.home_choose_address)
            .setItems(urls.toTypedArray()) { _, index -> copyAddress(urls[index], guide) }
            .setNegativeButton(R.string.action_cancel, null).show()
    }

    private fun copyAddress(origin: String?, guide: Boolean = false) {
        val url = origin?.let { if (guide) "$it/api/v1/guide" else it } ?: return
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(
            ClipData.newPlainText(getString(if (guide) R.string.ai_guide_clip_label else R.string.control_address_clip_label), url))
        Toast.makeText(this, getString(R.string.home_address_copied), Toast.LENGTH_SHORT).show()
    }

    private fun explain(title: Int, message: Int, action: Int, run: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(action) { _, _ -> run() }.show()
    }

    private fun showAccessibilityDisclosure() {
        explain(R.string.accessibility_disclosure_title, R.string.accessibility_disclosure_message, R.string.action_continue) {
            if (!openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))) {
                showUnavailable(getString(R.string.accessibility_settings_unavailable))
            }
        }
    }

    private fun startControlService() {
        val intent = Intent(this, RemoteControlService::class.java).setAction(RemoteControlService.ACTION_START_SERVER)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
    }

    @Suppress("DEPRECATION")
    private fun requestScreenCapture() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            val intent = if (Build.VERSION.SDK_INT >= 34) manager.createScreenCaptureIntent(
                android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
                else manager.createScreenCaptureIntent()
            startActivityForResult(intent, REQUEST_SCREEN_CAPTURE)
        } catch (_: ActivityNotFoundException) {
            showUnavailable(getString(R.string.capture_unavailable))
        } catch (_: SecurityException) {
            showUnavailable(getString(R.string.capture_unavailable))
        }
    }

    @Deprecated("MediaProjection consent uses the platform activity result API on Android 9")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SCREEN_CAPTURE || resultCode != RESULT_OK || data == null) return
        val intent = Intent(this, RemoteControlService::class.java)
            .setAction(RemoteControlService.ACTION_START_CAPTURE)
            .putExtra(RemoteControlService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(RemoteControlService.EXTRA_RESULT_DATA, data)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
    }

    private fun requestPlaybackAudio() {
        if (Build.VERSION.SDK_INT < 29) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_PLAYBACK_AUDIO)
        } else if (RemoteControlService.captureStatus?.mediaProjectionActive != true) requestScreenCapture()
        else Toast.makeText(this, getString(R.string.home_audio_allowed), Toast.LENGTH_SHORT).show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PLAYBACK_AUDIO &&
            grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) requestPlaybackAudio()
    }

    private fun batteryExempt(): Boolean? =
        if (Build.VERSION.SDK_INT < 23) true else
            (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isIgnoringBatteryOptimizations(packageName)

    private fun notificationsEnabled(): Boolean? =
        if (Build.VERSION.SDK_INT >= 24) (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .areNotificationsEnabled() else null

    private fun openBatterySettings() {
        if (Build.VERSION.SDK_INT < 23) {
            openAppSettings()
            return
        }
        if (batteryExempt() == false && openSettings(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")))) return
        if (!openSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) openAppSettings()
    }

    private fun openNotificationSettings() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            val preferences = getPreferences(Context.MODE_PRIVATE)
            if (!preferences.getBoolean("notification_permission_requested", false) ||
                shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
            ) {
                preferences.edit().putBoolean("notification_permission_requested", true).apply()
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2001)
            } else if (!openSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))) openAppSettings()
        } else if (Build.VERSION.SDK_INT >= 26) {
            if (!openSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))) openAppSettings()
        } else openAppSettings()
    }

    private fun openAppSettings() {
        if (!openSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))) {
            showUnavailable(getString(R.string.setup_settings_unavailable))
        }
    }

    private fun openSettings(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun showUnavailable(message: String) {
        AlertDialog.Builder(this).setMessage(message).setPositiveButton(android.R.string.ok, null).show()
    }

    private fun TextView.updateText(value: String) {
        if (text.toString() != value) text = value
    }

    private companion object {
        const val REQUEST_SCREEN_CAPTURE = 1001
        const val REQUEST_PLAYBACK_AUDIO = 1002
    }
}
