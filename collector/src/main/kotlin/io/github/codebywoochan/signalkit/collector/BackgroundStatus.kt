package io.github.codebywoochan.signalkit.collector

import android.annotation.SuppressLint
import android.app.usage.UsageStatsManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * Background execution status and shortcuts to the related settings screens.
 * Uses public Android APIs and Samsung's documented deep link only.
 */
public object BackgroundStatus {

    public fun isIgnoringBatteryOptimizations(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    /**
     * App standby bucket as a short label, or "-" below API 28. Higher buckets are more restricted.
     * 5 is STANDBY_BUCKET_EXEMPTED (not in the public SDK) and 45 is STANDBY_BUCKET_RESTRICTED (API 30).
     */
    public fun standbyBucketLabel(context: Context): String {
        if (Build.VERSION.SDK_INT < 28) return "-"
        return when (val b = context.getSystemService(UsageStatsManager::class.java).appStandbyBucket) {
            5 -> "EXEMPTED (system exemption, least restricted)"
            UsageStatsManager.STANDBY_BUCKET_ACTIVE -> "ACTIVE (not restricted)"
            UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> "WORKING_SET"
            UsageStatsManager.STANDBY_BUCKET_FREQUENT -> "FREQUENT"
            UsageStatsManager.STANDBY_BUCKET_RARE -> "RARE (restricted)"
            45 -> "RESTRICTED (strongly restricted)"
            else -> "OTHER ($b)"
        }
    }

    /**
     * Shows the system dialog asking the user to exempt this app from battery optimization.
     * The host manifest must declare REQUEST_IGNORE_BATTERY_OPTIMIZATIONS. Falls back to the
     * battery optimization list if the dialog can't be opened.
     */
    @SuppressLint("BatteryLife")
    public fun requestIgnoreBatteryOptimizations(context: Context) {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
        if (!start(context, direct)) start(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    /**
     * Opens Samsung's "Never sleeping apps" list, using the deep link from Samsung's developer documentation.
     * `activity_type`: 0 sleeping apps, 1 deep sleeping apps, 2 never sleeping apps.
     * Returns false on non-Samsung devices or if the screen can't be opened.
     */
    public fun openSamsungNeverSleepingApps(context: Context): Boolean = start(
        context,
        Intent("com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY")
            .setPackage("com.samsung.android.lool")
            .putExtra("activity_type", 2),
    )

    public val isSamsung: Boolean get() = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

    private fun start(context: Context, intent: Intent): Boolean = try {
        if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent); true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        false
    }
}
