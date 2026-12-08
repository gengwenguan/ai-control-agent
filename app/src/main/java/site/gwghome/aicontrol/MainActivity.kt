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
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import site.gwghome.aicontrol.control.AccessibilityBridge
import site.gwghome.aicontrol.tv.TvSetupManager
import site.gwghome.aicontrol.certificates.CertificateSettings
import site.gwghome.aicontrol.certificates.DeviceCertificates

class MainActivity : Activity() {
    private val profile by lazy { DeviceProfile.detect(this) }
    private val ui by lazy { NativeUi(this) }
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var statusText: TextView
    private var statusDetail: TextView? = null
    private var readinessBadge: TextView? = null
    private var captureSummary: TextView? = null
    private var accessibilityButton: Button? = null
    private var accessibilityManageButton: Button? = null
    private var accessibilityHelp: TextView? = null
    private var requiredBadge: TextView? = null
    private var batteryStatus: TextView? = null
    private var batteryButton: Button? = null
    private var accessibilityStatus: TextView? = null
    private var notificationStatus: TextView? = null
    private var notificationButton: Button? = null
    private var serviceStatus: TextView? = null
    private var captureStatus: TextView? = null
    private var audioStatus: TextView? = null
    private var startButton: Button? = null
    private var lanAccessText: TextView? = null
    private var copyLanButton: Button? = null
    private var copyAiGuideButton: Button? = null
    private var ipv6Access: LinearLayout? = null
    private var ipv6AccessText: TextView? = null
    private var optionalContent: LinearLayout? = null
    private var optionalHeader: TextView? = null
    private var certificateStatus: TextView? = null
    private var certificateSuffix: TextView? = null
    private var certificateAddress: TextView? = null
    private var certificateSave: Button? = null
    private var certificateDisable: Button? = null
    private var certificateCopy: Button? = null
    private val certificates by lazy { DeviceCertificates.get(this) }
    private var backgroundIndicator: OptionalIndicator? = null
    private var notificationIndicator: OptionalIndicator? = null
    private var captureIndicator: OptionalIndicator? = null
    private var guardianIndicator: OptionalIndicator? = null
    private var optionalExpanded = false
    private var lanUrls: List<String> = emptyList()
    private var ipv6Urls: List<String> = emptyList()
    private val refreshStatus = object : Runnable {
        override fun run() {
            updateStatus()
            updateLanAccess()
            handler.postDelayed(this, STATUS_REFRESH_MILLIS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        optionalExpanded = savedInstanceState?.getBoolean(STATE_OPTIONAL_EXPANDED, false) ?: false
        setContentView(buildContent())
        if (profile.isTv && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2001)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!profile.isTv && !RemoteControlService.isRunning) {
            startControlService()
        }
        updateLanAccess()
        handler.removeCallbacks(refreshStatus)
        handler.post(refreshStatus)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshStatus)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_OPTIONAL_EXPANDED, optionalExpanded)
        super.onSaveInstanceState(outState)
    }

    @Deprecated("MediaProjection consent uses the platform activity result API on Android 9")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SCREEN_CAPTURE || resultCode != RESULT_OK || data == null) {
            return
        }

        val serviceIntent = Intent(this, RemoteControlService::class.java)
            .setAction(RemoteControlService.ACTION_START_CAPTURE)
            .putExtra(RemoteControlService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(RemoteControlService.EXTRA_RESULT_DATA, data)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
    }

    private fun buildContent(): View {
        val container = ui.column().apply {
            setPadding(dp(if (profile.isTv) 48 else 20), dp(20), dp(if (profile.isTv) 48 else 20), dp(24))
        }
        val header = ui.row()
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_remote_control)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = ui.shape(NativeUi.GREEN_SOFT, 14)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        header.addView(ui.column().apply {
            addView(ui.text(getString(if (profile.isTv) R.string.tv_app_name else R.string.app_name), 26f, NativeUi.INK, true))
            addView(ui.text(getString(R.string.home_subtitle), 13f), ui.params(2))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
        container.addView(header, ui.params())

        val hero = ui.card(NativeUi.HERO)
        hero.addView(ui.row().apply {
            addView(ui.text(getString(R.string.home_status_label), 12f, NativeUi.HERO_MUTED),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            readinessBadge = ui.badge("").also { addView(it) }
        }, ui.params())
        statusText = ui.text("", 26f, NativeUi.WHITE, true)
        hero.addView(statusText, ui.params(12))
        statusDetail = ui.text("", 14f, NativeUi.HERO_MUTED).also { hero.addView(it, ui.params(6)) }
        serviceStatus = ui.text("", 12f, NativeUi.HERO_MUTED).also { hero.addView(it, ui.params(14)) }
        captureSummary = ui.text("", 12f, NativeUi.HERO_MUTED).also { hero.addView(it, ui.params(4)) }
        container.addView(hero, ui.params(20))

        val required = ui.card()
        required.addView(ui.row().apply {
            addView(ui.text(getString(R.string.setup_accessibility_title), 18f, NativeUi.INK, true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            requiredBadge = ui.badge(getString(R.string.home_required), NativeUi.MUTED, NativeUi.SURFACE)
                .also { addView(it) }
            accessibilityManageButton = ui.button(getString(R.string.button_manage_accessibility)) {
                showAccessibilityDisclosure()
            }.apply {
                contentDescription = getString(R.string.button_review_accessibility)
            }.also { addView(it, LinearLayout.LayoutParams(dp(72), ViewGroup.LayoutParams.WRAP_CONTENT)) }
        }, ui.params())
        accessibilityStatus = ui.text("").also { required.addView(it, ui.params(8)) }
        accessibilityHelp = ui.text(getString(R.string.setup_accessibility_help), 13f)
            .also { required.addView(it, ui.params(6)) }
        accessibilityButton = ui.button(getString(R.string.button_enable_accessibility), true) {
            showAccessibilityDisclosure()
        }.also { required.addView(it, ui.params(14)) }
        container.addView(required, ui.params(14))

        if (profile.isTv) {
            val controls = ui.card()
            startButton = ui.button(getString(R.string.button_start_server), true) { startControlService() }
                .also { controls.addView(it, ui.params()) }
            controls.addView(ui.button(getString(R.string.button_stop_control)) {
                startService(Intent(this, RemoteControlService::class.java).setAction(RemoteControlService.ACTION_STOP))
            }, ui.params(8))
            controls.addView(ui.button(getString(R.string.button_start_capture)) { requestScreenCapture() }, ui.params(8))
            container.addView(controls, ui.params(14))
        }

        val connection = ui.card()
        ui.title(connection, getString(if (profile.isTv) R.string.home_connect_tv else R.string.home_connect_title),
            getString(R.string.home_connect_help))
        connection.addView(ui.text(getString(R.string.home_lan_ipv4), 13f, NativeUi.INK, true), ui.params(14))
        lanAccessText = ui.text("", 13f, NativeUi.INK).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = ui.shape(NativeUi.SURFACE)
        }.also { connection.addView(it, ui.params(6)) }
        val copyActions = ui.row()
        copyLanButton = ui.button(getString(R.string.button_copy_lan_address), true) { copyLanAddress() }
            .also { copyActions.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
        copyAiGuideButton = ui.button(getString(R.string.button_copy_ai_guide_address)) { copyAiGuideAddress() }
            .also { copyActions.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(8) }) }
        connection.addView(copyActions, ui.params(12))
        connection.addView(ui.text(getString(R.string.home_ai_guide_help), 12f), ui.params(10))
        ipv6Access = ui.column().apply {
            addView(ui.text(getString(R.string.home_public_ipv6), 13f, NativeUi.INK, true), ui.params())
            ipv6AccessText = ui.text("", 13f, NativeUi.INK).apply {
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = ui.shape(NativeUi.SURFACE)
            }.also { addView(it, ui.params(6)) }
            addView(ui.row().apply {
                addView(ui.button(getString(R.string.button_copy_ipv6_address), true) {
                    copyIpv6Address(guide = false)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(ui.button(getString(R.string.button_copy_ipv6_guide)) {
                    copyIpv6Address(guide = true)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(8)
                })
            }, ui.params(12))
            addView(ui.text(getString(R.string.home_public_ipv6_help), 12f), ui.params(10))
            visibility = View.GONE
        }.also { connection.addView(it, ui.params(16)) }
        container.addView(connection, ui.params(14))

        if (!profile.isTv) {
            val optional = ui.card()
            optionalHeader = ui.text("", 18f, NativeUi.INK, true).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                compoundDrawablePadding = dp(12)
                isFocusable = true
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x18027450),
                    ui.shape(NativeUi.WHITE), null,
                )
                setOnClickListener {
                    optionalExpanded = !optionalExpanded
                    updateOptionalSection()
                }
            }.also { optional.addView(it, ui.params()) }
            optional.addView(ui.row().apply {
                backgroundIndicator = addOptionalIndicator(this, R.string.optional_background)
                notificationIndicator = addOptionalIndicator(this, R.string.optional_notifications, gap = true)
            }, ui.params(8))
            optional.addView(ui.row().apply {
                captureIndicator = addOptionalIndicator(this, R.string.optional_capture)
                guardianIndicator = addOptionalIndicator(this, R.string.optional_guardian, gap = true)
            }, ui.params(8))
            optional.addView(ui.text(getString(R.string.optional_indicator_help), 11f), ui.params(10))
            container.addView(optional, ui.params(14))
            optionalContent = ui.column().apply {
                addView(ui.text(getString(R.string.optional_settings_help), 13f), ui.params(12))
            }.also { optional.addView(it, ui.params()) }
            buildOptionalSettings(optionalContent!!)
            updateOptionalSection()
        }
        container.addView(ui.text(getString(R.string.home_footer), 12f).apply { gravity = Gravity.CENTER },
            ui.params(20))
        return ui.scroll(container)
    }

    private data class OptionalIndicator(val label: TextView, val dot: GradientDrawable)

    private fun addOptionalIndicator(row: LinearLayout, title: Int, gap: Boolean = false): OptionalIndicator {
        val dot = ui.shape(NativeUi.MUTED, 4).apply {
            setStroke(0, NativeUi.MUTED)
            setBounds(0, 0, dp(7), dp(7))
        }
        val label = ui.text(getString(title), 12f, NativeUi.INK).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(36)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = ui.shape(NativeUi.SURFACE, 10)
            compoundDrawablePadding = dp(8)
            setCompoundDrawablesRelative(dot, null, null, null)
        }
        row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            if (gap) marginStart = dp(8)
        })
        return OptionalIndicator(label, dot)
    }

    private fun OptionalIndicator?.update(enabled: Boolean?, state: String) {
        this ?: return
        dot.setColor(if (enabled == true) NativeUi.GREEN else NativeUi.MUTED)
        label.contentDescription = getString(R.string.optional_indicator_description, label.text, state)
    }

    private fun buildOptionalSettings(container: LinearLayout) {
        fun feature(title: Int, help: Int): LinearLayout = ui.column(16).apply {
            background = ui.shape(NativeUi.PAGE, 16)
            ui.title(this, getString(title), getString(help))
        }.also { container.addView(it, ui.params(12)) }

        val battery = feature(R.string.setup_battery_title, R.string.setup_battery_help)
        batteryStatus = ui.text("", 13f, NativeUi.GREEN).also { battery.addView(it, ui.params(10)) }
        batteryButton = ui.button(getString(R.string.button_allow_background_network)) { openBatterySettings() }
            .also { battery.addView(it, ui.params(12)) }

        val notifications = feature(R.string.setup_notifications_title, R.string.setup_notifications_help)
        notificationStatus = ui.text("", 13f, NativeUi.GREEN).also { notifications.addView(it, ui.params(10)) }
        notificationButton = ui.button(getString(R.string.button_allow_notifications)) { openNotificationSettings() }
            .also { notifications.addView(it, ui.params(12)) }
        notifications.addView(ui.button(getString(R.string.button_app_settings)) { openAppSettings() }, ui.params(8))
        notifications.addView(ui.text(getString(R.string.setup_vendor_help), 12f), ui.params(10))

        val capture = feature(R.string.setup_capture_title, R.string.setup_capture_help)
        captureStatus = ui.text("", 13f, NativeUi.GREEN).also { capture.addView(it, ui.params(10)) }
        capture.addView(ui.button(getString(R.string.button_start_capture)) { requestScreenCapture() }, ui.params(12))
        if (Build.VERSION.SDK_INT >= 29) {
            audioStatus = ui.text("", 13f, NativeUi.GREEN).also { capture.addView(it, ui.params(10)) }
            capture.addView(ui.text("可将应用播放的声音传到 HTTPS 远控页面；不采集麦克风。播放应用需允许系统捕获。", 12f), ui.params(8))
            capture.addView(ui.button("授权播放声音采集") { requestPlaybackAudio() }, ui.params(8))
        }

        val domain = feature(R.string.certificate_title, R.string.certificate_help)
        val initial = certificates.settings
        fun input(label: Int, hint: Int, value: String, type: Int): EditText {
            domain.addView(ui.text(getString(label), 13f, NativeUi.INK, true), ui.params(12))
            return EditText(this).apply {
                setText(value)
                setHint(hint)
                inputType = type
                setSingleLine(true)
                setTextColor(NativeUi.INK)
                setHintTextColor(NativeUi.MUTED)
                textSize = 14f
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = ui.shape(NativeUi.WHITE, 10, NativeUi.BORDER)
            }.also { domain.addView(it, ui.params(6)) }
        }
        val hub = input(R.string.certificate_hub_label, R.string.certificate_hub_hint, initial.hubUrl,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val token = input(R.string.certificate_token_label,
            if (initial.token.isEmpty()) R.string.certificate_token_hint else R.string.certificate_token_saved,
            "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            token.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val label = input(R.string.certificate_subdomain_label, R.string.certificate_subdomain_hint, initial.subdomain,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        certificateSuffix = ui.text("", 12f).also { domain.addView(it, ui.params(8)) }
        certificateStatus = ui.text("", 13f).also { domain.addView(it, ui.params(12)) }
        certificateAddress = ui.text("", 12f, NativeUi.INK).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }.also { domain.addView(it, ui.params(6)) }
        fun save(settings: CertificateSettings, disabled: Boolean) {
            certificateSave?.isEnabled = false
            certificateDisable?.isEnabled = false
            certificates.configure(settings) { error ->
                if (isFinishing || isDestroyed) return@configure
                certificateSave?.isEnabled = true
                certificateDisable?.isEnabled = true
                if (error != null) {
                    showUnavailable(getString(when (error) {
                        "invalid_hub_url" -> R.string.certificate_invalid_hub
                        "invalid_subdomain" -> R.string.certificate_invalid_subdomain
                        "invalid_token" -> R.string.certificate_invalid_token
                        else -> R.string.certificate_save_failed
                    }))
                } else {
                    token.setText("")
                    token.setHint(if (disabled) R.string.certificate_token_hint else R.string.certificate_token_saved)
                    if (disabled) {
                        hub.setText("")
                        label.setText("")
                    }
                }
                updateCertificateStatus()
            }
        }
        certificateSave = ui.button(getString(R.string.certificate_save), true) {
            save(CertificateSettings(hub.text.toString(), token.text.toString(), label.text.toString()), false)
        }.also { domain.addView(it, ui.params(12)) }
        certificateDisable = ui.button(getString(R.string.certificate_disable)) {
            save(CertificateSettings(), true)
        }.also { domain.addView(it, ui.params(8)) }
        certificateCopy = ui.button(getString(R.string.certificate_copy)) {
            if (certificates.active) copyAddress("https://${certificates.status.domain}:9443", false)
        }.also { domain.addView(it, ui.params(8)) }

        val television = feature(R.string.setup_tv_title, R.string.setup_tv_help)
        television.addView(ui.button(getString(R.string.button_setup_tv)) {
            startActivity(Intent(this, TvSetupActivity::class.java))
        }, ui.params(12))
    }

    private fun showAccessibilityDisclosure() {
        AlertDialog.Builder(this)
            .setTitle(R.string.accessibility_disclosure_title)
            .setMessage(R.string.accessibility_disclosure_message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_continue) { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: ActivityNotFoundException) {
                    showUnavailable(getString(R.string.accessibility_settings_unavailable))
                }
            }
            .show()
    }

    private fun updateOptionalSection() {
        optionalContent?.visibility = if (optionalExpanded) View.VISIBLE else View.GONE
        optionalHeader?.apply {
            text = getString(
                if (optionalExpanded) {
                    R.string.optional_settings_title_expanded
                } else {
                    R.string.optional_settings_title_collapsed
                },
            )
            setCompoundDrawablesRelativeWithIntrinsicBounds(
                0,
                0,
                if (optionalExpanded) R.drawable.ic_expand_more else R.drawable.ic_expand_left,
                0,
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                stateDescription = getString(if (optionalExpanded) R.string.home_expanded else R.string.home_collapsed)
            }
        }
    }

    private fun startControlService() {
        val intent = Intent(this, RemoteControlService::class.java)
            .setAction(RemoteControlService.ACTION_START_SERVER)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    @Suppress("DEPRECATION")
    private fun requestScreenCapture() {
        val projectionManager = getSystemService(
            Context.MEDIA_PROJECTION_SERVICE,
        ) as MediaProjectionManager
        try {
            val captureIntent = if (Build.VERSION.SDK_INT >= 34) {
                projectionManager.createScreenCaptureIntent(
                    android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
            } else projectionManager.createScreenCaptureIntent()
            startActivityForResult(captureIntent, REQUEST_SCREEN_CAPTURE)
        } catch (_: ActivityNotFoundException) {
            showUnavailable(getString(R.string.capture_unavailable))
        } catch (_: SecurityException) {
            showUnavailable(getString(R.string.capture_unavailable))
        }
    }

    private fun requestPlaybackAudio() {
        if (Build.VERSION.SDK_INT < 29) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_PLAYBACK_AUDIO)
        } else if (RemoteControlService.captureStatus?.mediaProjectionActive != true) {
            requestScreenCapture()
        } else Toast.makeText(this, "已授权，可在远控网页的视频模式中开启声音", Toast.LENGTH_SHORT).show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PLAYBACK_AUDIO &&
            grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) requestPlaybackAudio()
    }

    private fun showUnavailable(message: String) {
        AlertDialog.Builder(this).setMessage(message).setPositiveButton(android.R.string.ok, null).show()
    }

    private fun updateLanAccess() {
        val (lan, ipv6) = localDeviceUrls()
        lanUrls = lan
        ipv6Urls = ipv6
        lanAccessText?.updateText(
            if (lanUrls.isEmpty()) {
                getString(R.string.lan_access_unavailable)
            } else {
                lanUrls.joinToString("\n")
            },
        )
        copyLanButton?.isEnabled = lanUrls.isNotEmpty()
        copyAiGuideButton?.isEnabled = lanUrls.isNotEmpty()
        ipv6AccessText?.updateText(ipv6Urls.joinToString("\n"))
        ipv6Access?.visibility = if (ipv6Urls.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun copyLanAddress() {
        copyAddress(lanUrls.firstOrNull(), guide = false)
    }

    private fun copyAiGuideAddress() {
        copyAddress(lanUrls.firstOrNull(), guide = true)
    }

    private fun copyIpv6Address(guide: Boolean) {
        if (ipv6Urls.size <= 1) {
            copyAddress(ipv6Urls.firstOrNull(), guide)
        } else {
            val urls = ipv6Urls.toList()
            AlertDialog.Builder(this)
                .setTitle(R.string.ipv6_address_choice)
                .setItems(urls.toTypedArray()) { _, index -> copyAddress(urls[index], guide) }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }
    }

    private fun copyAddress(origin: String?, guide: Boolean) {
        val url = origin?.let { if (guide) "$it/api/v1/guide" else it } ?: return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(
            getString(if (guide) R.string.ai_guide_clip_label else R.string.control_address_clip_label), url,
        ))
        Toast.makeText(this, getString(
            if (guide) R.string.ai_guide_copied else R.string.lan_access_copied, url,
        ), Toast.LENGTH_SHORT).show()
    }

    private fun updateStatus() {
        if (Build.VERSION.SDK_INT >= 29) {
            audioStatus?.updateText(if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
                if (RemoteControlService.captureStatus?.mediaProjectionActive == true)
                    "播放声音权限与屏幕捕获已授权"
                else "播放声音权限已授权；还需屏幕捕获授权"
            }
                else "播放声音权限未授权")
        }
        updateCertificateStatus()
        val connected = AccessibilityBridge.isConnected
        val running = RemoteControlService.isRunning
        val capture = RemoteControlService.captureStatus
        val batteryExempt = batteryExempt()
        val notifications = notificationsEnabled()
        backgroundIndicator.update(
            batteryExempt.takeUnless { Build.VERSION.SDK_INT < Build.VERSION_CODES.M },
            getString(when {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.M -> R.string.optional_not_required
                batteryExempt == true -> R.string.optional_allowed
                batteryExempt == false -> R.string.optional_not_allowed
                else -> R.string.optional_unknown
            }),
        )
        notificationIndicator.update(notifications, getString(when (notifications) {
            true -> R.string.optional_allowed
            false -> R.string.optional_not_allowed
            null -> R.string.optional_unknown
        }))
        captureIndicator.update(capture?.mediaProjectionActive == true, getString(
            if (capture?.mediaProjectionActive == true) R.string.optional_authorized else R.string.optional_not_authorized,
        ))
        if (guardianIndicator != null) {
            val enabled = TvSetupManager.get(this).guardianState.enabled
            guardianIndicator.update(enabled, getString(
                if (enabled) R.string.optional_enabled else R.string.optional_disabled,
            ))
        }
        batteryStatus?.updateText(getString(when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M -> R.string.setup_battery_not_required
            batteryExempt == true -> R.string.setup_battery_allowed
            batteryExempt == false -> R.string.setup_battery_pending
            else -> R.string.setup_battery_unknown
        }))
        batteryButton?.updateText(getString(if (batteryExempt == false) {
            R.string.button_allow_background_network
        } else R.string.button_review_battery))
        accessibilityStatus?.updateText(getString(if (connected) {
            R.string.setup_accessibility_connected
        } else R.string.setup_accessibility_pending))
        accessibilityStatus?.setTextColor(if (connected) NativeUi.GREEN else NativeUi.AMBER)
        accessibilityManageButton?.visibility = if (connected) View.VISIBLE else View.GONE
        requiredBadge?.visibility = if (connected) View.GONE else View.VISIBLE
        accessibilityHelp?.visibility = if (connected) View.GONE else View.VISIBLE
        accessibilityButton?.visibility = if (connected) View.GONE else View.VISIBLE
        notificationStatus?.updateText(getString(when (notifications) {
            true -> R.string.setup_notifications_allowed
            false -> R.string.setup_notifications_pending
            null -> R.string.setup_notifications_unknown
        }))
        notificationButton?.updateText(getString(if (notifications == false) {
            R.string.button_allow_notifications
        } else R.string.button_review_notifications))
        serviceStatus?.updateText(getString(if (running) R.string.home_service_running else R.string.setup_service_pending))
        val ready = connected && running
        readinessBadge?.apply {
            updateText(getString(if (ready) R.string.home_ready_badge else R.string.home_pending_badge))
            setTextColor(if (ready) NativeUi.GREEN else NativeUi.AMBER)
            background = ui.shape(if (ready) NativeUi.GREEN_SOFT else NativeUi.AMBER_SOFT, 20)
        }
        captureSummary?.updateText(getString(
            when {
                capture?.captureAvailable == true -> R.string.home_capture_available
                !connected -> R.string.home_capture_pending_accessibility
                else -> R.string.home_capture_unavailable
            },
        ))
        statusDetail?.updateText(getString(when {
            !running && profile.isTv -> R.string.home_tv_service_help
            !running -> R.string.home_service_help
            !connected -> R.string.home_accessibility_help
            else -> R.string.home_ready_help
        }))
        startButton?.isEnabled = !running
        captureStatus?.updateText(getString(when {
            capture?.captureAvailable != true -> R.string.setup_capture_pending
            capture.source == "accessibility" -> R.string.setup_capture_accessibility
            capture.mode == "on_demand" -> R.string.setup_capture_projection_on_demand
            capture.mode == "paused" -> R.string.setup_capture_paused
            capture.captureActive -> R.string.setup_capture_active
            else -> R.string.setup_capture_active
        }))
        statusText.updateText(getString(when {
            !running -> R.string.home_service_stopped
            !connected -> R.string.home_needs_accessibility
            else -> R.string.home_ready
        }))
    }

    private fun updateCertificateStatus() {
        val text = certificateStatus ?: return
        val status = certificates.status
        val active = certificates.active
        val stage = getString(when {
            !certificates.settings.enabled -> R.string.certificate_idle
            !RemoteControlService.isRunning -> R.string.certificate_waiting_service
            status.state == "authorization_required" -> R.string.certificate_authorization_required
            status.state == "waiting_network" -> R.string.certificate_waiting_network
            status.state == "error" -> R.string.certificate_error
            active && status.state == "ready" -> R.string.certificate_ready
            else -> R.string.certificate_pending
        })
        val serviceText = if (active && status.state != "ready") {
            getString(R.string.certificate_existing_active, stage)
        } else stage
        val managementText = status.managementError?.let {
            val retry = if (status.retryAtEpoch > 0) {
                java.text.DateFormat.getDateTimeInstance().format(java.util.Date(status.retryAtEpoch * 1000))
            } else getString(R.string.certificate_retry_pending)
            getString(R.string.certificate_management_error, it, retry)
        }
        text.updateText(listOfNotNull(serviceText, managementText).joinToString("\n"))
        text.setTextColor(if (active) NativeUi.GREEN else NativeUi.MUTED)
        certificateSuffix?.updateText(if (status.baseDomain.isEmpty()) {
            getString(R.string.certificate_suffix_pending)
        } else getString(R.string.certificate_suffix, status.baseDomain))
        certificateAddress?.updateText(listOfNotNull(
            status.domain.takeIf { it.isNotEmpty() }?.let { "https://$it:9443" },
            status.ipv6.takeIf { it.isNotEmpty() },
        ).joinToString("\n"))
        certificateCopy?.isEnabled = active && status.domain.isNotEmpty()
    }

    private fun TextView.updateText(value: String) {
        if (text.toString() != value) text = value
    }

    private fun batteryExempt(): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return (getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isIgnoringBatteryOptimizations(packageName)
    }

    private fun notificationsEnabled(): Boolean? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).areNotificationsEnabled()
        } else null

    private fun openBatterySettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            openAppSettings()
            return
        }
        if (batteryExempt() == false && openSettings(Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName"),
            ))) return
        if (!openSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) openAppSettings()
    }

    private fun openNotificationSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            val preferences = getPreferences(Context.MODE_PRIVATE)
            if (!preferences.getBoolean("notification_permission_requested", false) ||
                shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
            ) {
                preferences.edit().putBoolean("notification_permission_requested", true).apply()
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2001)
            } else {
                if (!openSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))) openAppSettings()
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!openSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))) openAppSettings()
        } else {
            openAppSettings()
        }
    }

    private fun openAppSettings() {
        if (!openSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")))) {
            showUnavailable(getString(R.string.setup_settings_unavailable))
        }
    }

    private fun openSettings(intent: Intent): Boolean =
        try {
            startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val REQUEST_SCREEN_CAPTURE = 1001
        const val REQUEST_PLAYBACK_AUDIO = 1002
        const val STATUS_REFRESH_MILLIS = 1_000L
        const val STATE_OPTIONAL_EXPANDED = "optional_expanded"
    }
}
