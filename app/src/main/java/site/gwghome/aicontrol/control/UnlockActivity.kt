package site.gwghome.aicontrol.control

import android.annotation.TargetApi
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import java.util.UUID

/** A short-lived visible activity is required by requestDismissKeyguard. */
@TargetApi(Build.VERSION_CODES.O)
class UnlockActivity : Activity() {
    private var request: DismissRequest? = null

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val current = pending?.takeIf { it.id == intent.getStringExtra("requestId") && it.shouldContinue() }
        if (current == null) {
            finish()
            return
        }
        request = current
        current.activity = this
        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (keyguard.isKeyguardLocked && keyguard.isKeyguardSecure) {
            current.finish()
            return
        }
        try {
            keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = current.finish()
                override fun onDismissCancelled() = current.finish()
                override fun onDismissError() = current.finish()
            })
        } catch (_: RuntimeException) {
            current.finish()
        }
    }

    override fun onDestroy() {
        request?.finish()
        super.onDestroy()
    }

    internal class DismissRequest(
        val shouldContinue: () -> Boolean,
        private val complete: () -> Unit,
    ) {
        val id: String = UUID.randomUUID().toString()
        var activity: UnlockActivity? = null
        private var done = false

        fun finish() {
            if (done) return
            cancel()
            complete()
        }

        fun cancel() {
            if (done) return
            done = true
            if (pending === this) pending = null
            activity?.finish()
            activity = null
        }
    }

    companion object {
        private var pending: DismissRequest? = null

        internal fun dismiss(context: Context, shouldContinue: () -> Boolean, complete: () -> Unit): DismissRequest {
            val request = DismissRequest(shouldContinue, complete)
            pending = request
            try {
                context.startActivity(Intent(context, UnlockActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    .putExtra("requestId", request.id))
            } catch (_: RuntimeException) {
                request.finish()
            }
            return request
        }
    }
}
