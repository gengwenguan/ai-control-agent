package site.gwghome.aicontrol

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import site.gwghome.aicontrol.capture.AccessibilityScreenshotController
import site.gwghome.aicontrol.capture.CaptureDemand
import site.gwghome.aicontrol.capture.FrameStore
import site.gwghome.aicontrol.capture.PhoneCaptureRouter
import site.gwghome.aicontrol.capture.ScreenCaptureController
import site.gwghome.aicontrol.server.ControlHttpServer
import site.gwghome.aicontrol.server.HubRoomSettings
import site.gwghome.aicontrol.certificates.DeviceCertificates
import site.gwghome.aicontrol.tv.TvSetupManager

class RemoteControlService : Service() {
    private val frameStore = FrameStore()
    private val profile by lazy { DeviceProfile.detect(this) }
    @Volatile private var captureController: ScreenCaptureController? = null
    private var accessibilityCaptureController: AccessibilityScreenshotController? = null
    private var phoneCaptureRouter: PhoneCaptureRouter? = null
    private var httpServer: ControlHttpServer? = null
    private var certificates: DeviceCertificates? = null

    override fun onCreate() {
        super.onCreate()
        if (!profile.isTv) {
            val accessibility = AccessibilityScreenshotController(this, frameStore)
            accessibilityCaptureController = accessibility
            phoneCaptureRouter = PhoneCaptureRouter(
                frameStore = frameStore,
                projectionDemand = { captureController?.demand },
                accessibilityDemand = accessibility,
            )
        }
        httpServer = ControlHttpServer(
            this,
            frameStore,
            captureDemand = {
                if (profile.isTv) captureController?.demand else phoneCaptureRouter
            },
            httpsStatus = { certificates?.publicStatus() },
            videoStream = { captureController?.video },
            audioStream = { captureController?.audio },
        ).also {
            it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        }
        activeHttpServer = httpServer
        activeFrameStore = frameStore
        activeCaptureDemandProvider = {
            if (profile.isTv) captureController?.demand else phoneCaptureRouter
        }
        isRunning = true
        if (!profile.isTv) {
            // Optional certificate setup must not prevent the basic control service from starting.
            runCatching {
                DeviceCertificates.get(this).also {
                    certificates = it
                    it.attach(requireNotNull(httpServer))
                }
            }
            TvSetupManager.get(this).onControlServiceStarted()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_START_CAPTURE) {
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
            @Suppress("DEPRECATION")
            val resultData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
            if (resultCode != 0 && resultData != null) {
                try {
                    startForegroundCompat(buildNotification(getString(R.string.notification_text)), capture = true)
                    startCapture(resultCode, resultData)
                } catch (error: RuntimeException) {
                    Log.w("RemoteControlService", "Screen capture unavailable", error)
                    startForegroundCompat(buildNotification(getString(R.string.notification_capture_stopped)), capture = false)
                }
            } else {
                startForegroundCompat(buildNotification(getString(R.string.notification_server)), captureController != null)
            }
        } else {
            startForegroundCompat(
                buildNotification(getString(if (captureController != null) R.string.notification_text else R.string.notification_server)),
                captureController != null,
            )
        }
        if (!profile.isTv) httpServer?.hub?.configure(HubRoomSettings.load(this))
        return START_STICKY
    }

    override fun onDestroy() {
        activeHttpServer = null
        httpServer?.hub?.configure(null)
        if (profile.isTv) {
            TvSetupManager.get(this).cancel()
        } else {
            TvSetupManager.get(this).onControlServiceStopped()
        }
        captureController?.close()
        captureController = null
        accessibilityCaptureController?.close()
        accessibilityCaptureController = null
        phoneCaptureRouter = null
        certificates?.detach()
        certificates = null
        httpServer?.stop()
        httpServer = null
        isRunning = false
        activeFrameStore = null
        activeCaptureDemandProvider = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startCapture(resultCode: Int, resultData: Intent) {
        accessibilityCaptureController?.suspendForProjection()
        captureController?.close()
        val projectionManager = getSystemService(
            Context.MEDIA_PROJECTION_SERVICE,
        ) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        var created: ScreenCaptureController? = null
        created = ScreenCaptureController(
            context = this,
            mediaProjection = projection,
            frameStore = frameStore,
            onProjectionStopped = {
                Handler(Looper.getMainLooper()).post {
                    if (isRunning && captureController === created) {
                        captureController = null
                        startForegroundCompat(
                            buildNotification(getString(R.string.notification_capture_stopped)),
                            capture = false,
                        )
                    }
                }
            },
        )
        captureController = created
    }

    private fun startForegroundCompat(notification: Notification, capture: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val serverType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            startForeground(
                NOTIFICATION_ID,
                notification,
                serverType or if (capture) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(text: String): Notification {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    getString(R.string.notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }

        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val activityIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            pendingFlags,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RemoteControlService::class.java).setAction(ACTION_STOP),
            pendingFlags,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_remote_control)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setContentIntent(activityIntent)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.notification_action_stop),
                stopIntent,
            )
            .build()
    }

    companion object {
        const val ACTION_START_SERVER = "site.gwghome.aicontrol.START_SERVER"
        const val ACTION_START_CAPTURE = "site.gwghome.aicontrol.START_CAPTURE"
        const val ACTION_STOP = "site.gwghome.aicontrol.STOP"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"

        private const val NOTIFICATION_CHANNEL_ID = "remote_control"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set
        @Volatile private var activeFrameStore: FrameStore? = null
        @Volatile private var activeCaptureDemandProvider: (() -> CaptureDemand?)? = null
        @Volatile private var activeHttpServer: ControlHttpServer? = null
        internal fun hubPhase(settings: HubRoomSettings): String =
            activeHttpServer?.hub?.phaseFor(settings) ?: "disabled"
        val captureStatus: PhoneCaptureState?
            get() = activeFrameStore?.status()?.let {
                val demand = activeCaptureDemandProvider?.invoke()
                PhoneCaptureState(
                    captureAvailable = demand?.isAvailable == true,
                    captureActive = it.projectionActive,
                    source = it.captureSource ?: demand?.source,
                    mode = demand?.schedule()?.mode,
                    mediaProjectionActive = demand?.let {
                        it.isAvailable && it.source == "media_projection"
                    } == true,
                )
            }
    }
}

data class PhoneCaptureState(
    val captureAvailable: Boolean,
    val captureActive: Boolean,
    val source: String?,
    val mode: String?,
    val mediaProjectionActive: Boolean,
)
