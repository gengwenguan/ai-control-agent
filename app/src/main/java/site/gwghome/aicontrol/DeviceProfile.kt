package site.gwghome.aicontrol

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration

data class DeviceProfile(val isTv: Boolean) {
    val type: String get() = if (isTv) "tv" else "phone"

    companion object {
        fun detect(context: Context): DeviceProfile = DeviceProfile(
            (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType ==
                Configuration.UI_MODE_TYPE_TELEVISION ||
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEVISION),
        )
    }
}
