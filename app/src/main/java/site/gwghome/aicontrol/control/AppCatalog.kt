package site.gwghome.aicontrol.control

import android.content.Context
import android.content.Intent
import site.gwghome.aicontrol.DeviceProfile

data class LaunchableApp(
    val packageName: String,
    val label: String,
    val launchIntent: Intent,
)

class AppCatalog(context: Context) {
    private val packageManager = (context.applicationContext ?: context).packageManager
    private val profile = DeviceProfile.detect(context)

    @Suppress("DEPRECATION")
    fun list(query: String = ""): List<LaunchableApp> {
        val categories = if (profile.isTv) {
            listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)
        } else {
            listOf(Intent.CATEGORY_LAUNCHER)
        }
        return categories.flatMap { category ->
            packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category), 0)
        }
            .distinctBy { it.activityInfo.packageName }
            .mapNotNull { resolved ->
                val packageName = resolved.activityInfo.packageName
                val label = resolved.loadLabel(packageManager).toString()
                if (!label.contains(query, ignoreCase = true) &&
                    !packageName.contains(query, ignoreCase = true)
                ) {
                    return@mapNotNull null
                }
                val launchIntent = launchIntent(packageName) ?: return@mapNotNull null
                LaunchableApp(packageName, label, launchIntent)
            }
            .sortedWith(compareBy<LaunchableApp> { it.label }.thenBy { it.packageName })
    }

    fun launchIntent(packageName: String): Intent? =
        ((if (profile.isTv) packageManager.getLeanbackLaunchIntentForPackage(packageName) else null)
            ?: packageManager.getLaunchIntentForPackage(packageName))?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
}
