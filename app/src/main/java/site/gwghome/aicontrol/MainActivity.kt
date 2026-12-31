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
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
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
    private lateinit var statusBadge: TextView
    private lateinit var statusText: TextView
    private lateinit var statusDetail: TextView
    private lateinit var statusAction: Button
    private var stopButton: Button? = null
    private var setupBanner: LinearLayout? = null
    private lateinit var lanAddress: TextView
    private var copyLan: Button? = null
    private var tvQrImage: ImageView? = null
    private var tvQrBox: View? = null
    private var lastQrUrl: String? = null
    private lateinit var accessibilityRow: NativeUi.SettingsRow
    private lateinit var captureRow: NativeUi.SettingsRow
    private var audioRow: NativeUi.SettingsRow? = null
    private var batteryRow: NativeUi.SettingsRow? = null
    private var notificationRow: NativeUi.SettingsRow? = null
    private var tvRow: NativeUi.SettingsRow? = null

    private var certificateSummaryRow: NativeUi.SettingsRow? = null
    private var certificateExpandedBox: LinearLayout? = null
    private var certificateStatus: TextView? = null
    private var certificateAddress: TextView? = null
    private var certificateCopy: Button? = null
    private var certificateConfigure: Button? = null

    private var hubSummaryRow: NativeUi.SettingsRow? = null
    private var hubExpandedBox: LinearLayout? = null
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
        setContentView(if (profile.isTv) buildTvContent() else buildPhoneContent())
        if (profile.isTv) {
            statusAction.post { statusAction.requestFocus() }
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2001)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!profile.isTv && !RemoteControlService.isRunning && !userStoppedManually) {
            startControlService()
        }
        handler.removeCallbacks(refreshStatus)
        handler.post(refreshStatus)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshStatus)
        super.onPause()
    }

    private fun buildTvContent(): View {
        val page = ui.column().apply {
            setPadding(ui.dp(36), ui.dp(20), ui.dp(36), ui.dp(24))
        }
        val header = ui.row()
        val titleText = ui.text(getString(R.string.tv_app_name), 26f, ui.ink, true)
        header.addView(titleText, LinearLayout.LayoutParams(-2, -2))
        statusBadge = ui.badge(getString(R.string.home_pending_badge), ui.amber, ui.amberSoft)
        header.addView(statusBadge, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(14) })
        val spacer = View(this)
        header.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))
        header.addView(
            ui.badge(getString(R.string.home_tv_port_chip), ui.muted, ui.surface),
            LinearLayout.LayoutParams(-2, -2),
        )
        page.addView(header, ui.params())

        val columns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        val left = ui.column()
        val serviceCard = ui.card()
        statusText = ui.text("", 20f, ui.ink, true)
        statusDetail = ui.text("", 15f, ui.muted)
        statusAction = ui.button("", primary = true) {
            when {
                !RemoteControlService.isRunning -> {
                    userStoppedManually = false
                    startControlService()
                }
                !AccessibilityBridge.isConnected -> showAccessibilityDisclosure()
                else -> requestScreenCapture()
            }
        }
        stopButton = ui.button(getString(R.string.button_stop_control), danger = true) {
            userStoppedManually = true
            startService(Intent(this, RemoteControlService::class.java).setAction(RemoteControlService.ACTION_STOP))
        }
        serviceCard.addView(statusText, ui.params())
        serviceCard.addView(statusDetail, ui.params(8))
        serviceCard.addView(statusAction, ui.params(16))
        serviceCard.addView(stopButton, ui.params(10))
        left.addView(serviceCard, ui.params())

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
        left.addView(permissions, ui.params(16))

        val right = ui.column()
        val qrCard = ui.card()
        ui.title(qrCard, getString(R.string.home_tv_scan_title), getString(R.string.home_same_network_help))
        val qrWrapper = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10))
            background = ui.shape(Color.WHITE, 14, ui.border, 1)
            visibility = View.GONE
        }
        val qrImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = getString(R.string.home_tv_scan_title)
        }
        val qrPx = ui.dp(180)
        qrWrapper.addView(qrImg, LinearLayout.LayoutParams(qrPx, qrPx))
        tvQrBox = qrWrapper
        tvQrImage = qrImg
        val qrContainer = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            addView(qrWrapper, LinearLayout.LayoutParams(-2, -2))
        }
        qrCard.addView(qrContainer, ui.params(14))

        lanAddress = ui.text("", 19f, ui.ink, true).apply {
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
            setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12))
            background = ui.shape(ui.surface, 12, ui.border, 1)
        }
        qrCard.addView(lanAddress, ui.params(14))

        val secondaryRow = ui.row()
        secondaryRow.addView(
            ui.button(getString(R.string.home_network_details)) { showNetworkDetails() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = ui.dp(6)
            },
        )
        secondaryRow.addView(
            ui.button(getString(R.string.home_ai_title)) { showAiGuide() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = ui.dp(6)
            },
        )
        qrCard.addView(secondaryRow, ui.params(14))
        right.addView(qrCard, ui.params())

        columns.addView(left, LinearLayout.LayoutParams(0, -2, 1.05f).apply {
            marginEnd = ui.dp(10)
        })
        columns.addView(right, LinearLayout.LayoutParams(0, -2, 0.95f).apply {
            marginStart = ui.dp(10)
        })
        page.addView(columns, ui.params(18))
        return ui.scroll(page)
    }

    private fun buildPhoneContent(): View {
        val page = ui.column().apply {
            setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(24))
        }
        val header = ui.row()
        val titles = ui.column()
        titles.addView(ui.text(getString(R.string.app_name), 22f, ui.ink, true), ui.params())
        titles.addView(ui.text(getString(R.string.home_device_role), 13f, ui.muted), ui.params(3))
        header.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        statusBadge = ui.badge(getString(R.string.home_pending_badge), ui.amber, ui.amberSoft)
        header.addView(statusBadge, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(10) })
        page.addView(header, ui.params())

        val statusCard = ui.card()
        statusText = ui.text("", 17f, ui.ink, true)
        statusDetail = ui.text("", 13f, ui.muted)
        statusAction = ui.button("", primary = true) {
            when {
                !RemoteControlService.isRunning -> {
                    userStoppedManually = false
                    startControlService()
                }
                !AccessibilityBridge.isConnected -> showAccessibilityDisclosure()
                else -> requestScreenCapture()
            }
        }
        stopButton = ui.compactButton(getString(R.string.button_stop_control), danger = true) {
            userStoppedManually = true
            startService(Intent(this, RemoteControlService::class.java).setAction(RemoteControlService.ACTION_STOP))
        }
        statusCard.addView(statusText, ui.params())
        statusCard.addView(statusDetail, ui.params(6))
        statusCard.addView(statusAction, ui.params(12))
        statusCard.addView(stopButton, ui.params(8))
        page.addView(statusCard, ui.params(12))

        val banner = ui.card(ui.accentSoft, ui.accent).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { showAccessibilityDisclosure() }
        }
        banner.addView(ui.text(getString(R.string.home_setup_banner_title), 14f, ui.accent, true), ui.params())
        banner.addView(ui.text(getString(R.string.home_setup_banner_help), 13f, ui.ink), ui.params(4))
        setupBanner = banner
        page.addView(banner, ui.params(10))

        val connectCard = ui.card()
        ui.title(connectCard, getString(R.string.home_connect_title))
        val lanHeader = ui.row()
        lanHeader.addView(
            ui.text(getString(R.string.home_same_network), 14f, ui.ink, true),
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        lanHeader.addView(
            ui.badge(getString(R.string.home_lan_security_chip), ui.amber, ui.amberSoft).apply {
                textSize = 10.5f
                setPadding(ui.dp(8), dpOr(3), ui.dp(8), dpOr(3))
            },
            LinearLayout.LayoutParams(-2, -2),
        )
        connectCard.addView(lanHeader, ui.params(12))
        lanAddress = addressView(connectCard)
        copyLan = ui.button(getString(R.string.button_copy_lan_address), primary = true) {
            chooseAddress(lanUrls, false)
        }.also { connectCard.addView(it, ui.params(10)) }

        connectCard.addView(ui.divider())
        addCertificateSection(connectCard)
        if (BuildConfig.MOQ_ENABLED) {
            connectCard.addView(ui.divider())
            addHubSection(connectCard)
        }
        page.addView(connectCard, ui.params(12))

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
            update(getString(R.string.home_vendor_pending), null)
            view.setOnClickListener {
                explain(R.string.home_vendor_title, R.string.setup_vendor_help, R.string.button_app_settings) {
                    openAppSettings()
                }
            }
        }
        page.addView(permissions, ui.params(12))

        val tools = ui.card()
        ui.title(tools, getString(R.string.home_more_tools))
        ui.settingsRow(tools, getString(R.string.home_ai_title)) { showAiGuide() }
            .update(getString(R.string.home_ai_help), null)
        ui.settingsRow(tools, getString(R.string.home_network_details)) { showNetworkDetails() }
            .update(getString(R.string.home_network_details_help), null)
        tvRow = ui.settingsRow(tools, getString(R.string.setup_tv_title)) {
            startActivity(Intent(this, TvSetupActivity::class.java))
        }
        page.addView(tools, ui.params(12))
        return ui.scroll(page)
    }

    private fun dpOr(value: Int) = ui.dp(value)

    private fun addressView(parent: LinearLayout): TextView = ui.text("", 13f, ui.ink).apply {
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
        background = ui.shape(ui.surface, 10, ui.border, 1)
    }.also { parent.addView(it, ui.params(8)) }

    private fun openConnectionSettings(kind: String) {
        startActivity(
            Intent(this, ConnectionSettingsActivity::class.java)
                .putExtra(ConnectionSettingsActivity.EXTRA_KIND, kind),
        )
    }

    private fun addCertificateSection(parent: LinearLayout) {
        certificateSummaryRow = ui.settingsRow(parent, getString(R.string.home_https_short_title)) {
            openConnectionSettings(ConnectionSettingsActivity.HTTPS)
        }
        val box = ui.column().apply {
            visibility = View.GONE
        }
        box.addView(ui.text(getString(R.string.home_https_short_title), 14f, ui.ink, true), ui.params(8))
        certificateStatus = ui.text("", 12.5f, ui.muted).also { box.addView(it, ui.params(4)) }
        certificateAddress = addressView(box)
        val actions = ui.row()
        certificateCopy = ui.compactButton(getString(R.string.certificate_copy), primary = true) {
            copyAddress(certificates.activeControlUrl)
        }.also {
            actions.addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = ui.dp(6) })
        }
        certificateConfigure = ui.compactButton(getString(R.string.home_edit_connection)) {
            openConnectionSettings(ConnectionSettingsActivity.HTTPS)
        }.also {
            actions.addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ui.dp(6) })
        }
        box.addView(actions, ui.params(8))
        certificateExpandedBox = box
        parent.addView(box, ui.params())
    }

    private fun addHubSection(parent: LinearLayout) {
        hubSummaryRow = ui.settingsRow(parent, getString(R.string.home_hub_short_title)) {
            openConnectionSettings(ConnectionSettingsActivity.HUB)
        }
        val box = ui.column().apply {
            visibility = View.GONE
        }
        box.addView(ui.text(getString(R.string.home_hub_short_title), 14f, ui.ink, true), ui.params(8))
        hubStatus = ui.text("", 12.5f, ui.muted).also { box.addView(it, ui.params(4)) }
        hubAddress = addressView(box).apply { id = R.id.hub_control_url }
        hubCopy = ui.compactButton(getString(R.string.hub_room_copy_control_url), primary = true) {
            copyAddress(HubRoomSettings.load(this)?.controlUrl)
        }.also { box.addView(it, ui.params(8)) }
        val actions = ui.row()
        hubConfigure = ui.compactButton(getString(R.string.home_edit_connection)) {
            openConnectionSettings(ConnectionSettingsActivity.HUB)
        }.also {
            actions.addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = ui.dp(6) })
        }
        hubDetails = ui.compactButton(getString(R.string.home_hub_api)) { showHubApi() }.also {
            actions.addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ui.dp(6) })
        }
        box.addView(actions, ui.params(8))
        hubExpandedBox = box
        parent.addView(box, ui.params())
    }

    private fun updateStatus() {
        val connected = AccessibilityBridge.isConnected
        val running = RemoteControlService.isRunning
        val capture = RemoteControlService.captureStatus
        val projection = capture?.mediaProjectionActive == true
        val screenshot = capture?.captureAvailable == true

        val (badgeText, badgeFg, badgeBg) = when {
            !running -> Triple(getString(R.string.home_service_stopped_badge), ui.muted, ui.surface)
            connected -> Triple(getString(R.string.home_ready_badge), ui.accent, ui.accentSoft)
            else -> Triple(getString(R.string.home_pending_badge), ui.amber, ui.amberSoft)
        }
        statusBadge.updateText(badgeText)
        statusBadge.setTextColor(badgeFg)
        statusBadge.background = ui.shape(badgeBg, 99, badgeBg, 0)

        statusText.updateText(
            getString(
                when {
                    !running -> R.string.home_service_stopped
                    !connected -> R.string.home_needs_accessibility
                    else -> R.string.home_service_running
                },
            ),
        )
        statusDetail.updateText(
            getString(
                when {
                    !running -> if (profile.isTv) R.string.home_tv_service_help else R.string.home_service_help
                    !connected -> R.string.home_accessibility_help
                    projection -> R.string.home_ready_projection
                    screenshot -> R.string.home_ready_screenshot
                    else -> R.string.home_ready_no_picture
                },
            ),
        )
        statusAction.visibility = if (!running || !connected || !screenshot) View.VISIBLE else View.GONE
        statusAction.updateText(
            getString(
                when {
                    !running -> R.string.button_start_server
                    !connected -> R.string.button_enable_accessibility
                    else -> R.string.button_start_capture
                },
            ),
        )
        if (profile.isTv) {
            stopButton?.isEnabled = running
        } else {
            stopButton?.visibility = if (running) View.VISIBLE else View.GONE
        }
        setupBanner?.visibility = if (!connected) View.VISIBLE else View.GONE

        accessibilityRow.update(
            getString(if (connected) R.string.home_control_allowed else R.string.home_control_pending),
            connected,
        )
        captureRow.update(
            getString(
                when {
                    projection -> R.string.home_picture_video
                    screenshot -> R.string.home_picture_screenshot
                    else -> R.string.home_picture_pending
                },
            ),
            projection || screenshot,
        )
        val audioAllowed = Build.VERSION.SDK_INT >= 29 &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        audioRow?.update(
            getString(
                when {
                    Build.VERSION.SDK_INT < 29 -> R.string.home_audio_unsupported
                    !audioAllowed -> R.string.home_audio_pending
                    !projection -> R.string.home_audio_needs_capture
                    else -> R.string.home_audio_allowed
                },
            ),
            when {
                Build.VERSION.SDK_INT < 29 -> null
                audioAllowed && projection -> true
                else -> false
            },
        )
        val battery = batteryExempt()
        batteryRow?.update(
            getString(
                when (battery) {
                    true -> if (Build.VERSION.SDK_INT < 23) R.string.setup_battery_not_required else R.string.setup_battery_allowed
                    false -> R.string.home_battery_pending
                    null -> R.string.home_battery_unknown
                },
            ),
            battery,
        )
        val notifications = notificationsEnabled()
        notificationRow?.update(
            getString(
                when (notifications) {
                    true -> R.string.optional_allowed
                    false -> R.string.optional_not_allowed
                    null -> R.string.optional_unknown
                },
            ),
            notifications,
        )
        val guardianOn = TvSetupManager.get(this).guardianState.enabled
        tvRow?.update(
            getString(if (guardianOn) R.string.home_tv_guardian_on else R.string.home_tv_tools),
            if (guardianOn) true else null,
        )

        val (lan, ipv6) = localDeviceUrls()
        lanUrls = lan
        ipv6Urls = ipv6
        lanAddress.updateText(lan.ifEmpty { listOf(getString(R.string.lan_access_unavailable)) }.joinToString("\n"))
        copyLan?.isEnabled = lan.isNotEmpty() && running

        if (profile.isTv) {
            val qrTarget = lan.firstOrNull()
            if (qrTarget != lastQrUrl) {
                lastQrUrl = qrTarget
                val bmp = qrTarget?.let { QrCodeEncoder.toBitmap(it, ui.dp(180)) }
                if (bmp != null) {
                    tvQrImage?.setImageBitmap(bmp)
                    tvQrBox?.visibility = View.VISIBLE
                } else {
                    tvQrBox?.visibility = View.GONE
                }
            }
            return
        }

        val certEnabled = certificates.settings.enabled
        certificateSummaryRow?.apply {
            view.visibility = if (certEnabled) View.GONE else View.VISIBLE
            update(getString(R.string.certificate_idle), null)
        }
        certificateExpandedBox?.visibility = if (certEnabled) View.VISIBLE else View.GONE
        if (certEnabled) {
            val active = certificates.activeControlUrl
            certificateStatus?.updateText(ConnectionSettingsActivity.certificateStatus(this, certificates))
            certificateAddress?.apply {
                updateText(active.orEmpty())
                visibility = if (active != null) View.VISIBLE else View.GONE
            }
            certificateCopy?.visibility = if (active != null) View.VISIBLE else View.GONE
        }

        val room = HubRoomSettings.load(this)
        hubSummaryRow?.apply {
            view.visibility = if (room == null) View.VISIBLE else View.GONE
            update(getString(R.string.hub_room_disabled), null)
        }
        hubExpandedBox?.visibility = if (room != null) View.VISIBLE else View.GONE
        if (room != null) {
            hubStatus?.updateText(ConnectionSettingsActivity.hubStatus(this, room))
            hubAddress?.apply {
                updateText(room.controlUrl ?: getString(R.string.hub_room_share_missing))
                visibility = View.VISIBLE
            }
            hubCopy?.visibility = if (room.controlUrl == null) View.GONE else View.VISIBLE
        }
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
        val text = getString(
            R.string.home_network_status,
            if (RemoteControlService.isRunning) getString(R.string.state_running) else getString(R.string.state_stopped),
            ipv6Urls.joinToString("\n").ifEmpty { getString(R.string.home_no_ipv6) },
        )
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
            ClipData.newPlainText(
                getString(if (guide) R.string.ai_guide_clip_label else R.string.control_address_clip_label),
                url,
            ),
        )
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
            val intent = if (Build.VERSION.SDK_INT >= 34) {
                manager.createScreenCaptureIntent(
                    android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay(),
                )
            } else {
                manager.createScreenCaptureIntent()
            }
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
        } else if (RemoteControlService.captureStatus?.mediaProjectionActive != true) {
            requestScreenCapture()
        } else {
            Toast.makeText(this, getString(R.string.home_audio_allowed), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PLAYBACK_AUDIO &&
            grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) requestPlaybackAudio()
    }

    private fun batteryExempt(): Boolean? =
        if (Build.VERSION.SDK_INT < 23) true
        else (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isIgnoringBatteryOptimizations(packageName)

    private fun notificationsEnabled(): Boolean? =
        if (Build.VERSION.SDK_INT >= 24) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).areNotificationsEnabled()
        } else null

    private fun openBatterySettings() {
        if (Build.VERSION.SDK_INT < 23) {
            openAppSettings()
            return
        }
        if (batteryExempt() == false && openSettings(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")),
            )
        ) return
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
            } else if (!openSettings(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
                )
            ) openAppSettings()
        } else if (Build.VERSION.SDK_INT >= 26) {
            if (!openSettings(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
                )
            ) openAppSettings()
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
        var userStoppedManually = false
    }
}
