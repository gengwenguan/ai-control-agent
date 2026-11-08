package site.gwghome.aicontrol.control

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager

data class DeviceState(
    val interactive: Boolean,
    val keyguardLocked: Boolean,
    val keyguardSecure: Boolean,
) {
    companion object {
        fun read(context: Context): DeviceState {
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            return DeviceState(power.isInteractive, keyguard.isKeyguardLocked, keyguard.isKeyguardSecure)
        }
    }
}
