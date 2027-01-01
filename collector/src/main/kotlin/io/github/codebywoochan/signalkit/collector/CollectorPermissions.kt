package io.github.codebywoochan.signalkit.collector

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Permission checks and intents for the related settings screens.
 *
 * Granted notification access doesn't mean the listener is connected; check
 * [SignalCollector.listenerConnection] for that.
 */
public object CollectorPermissions {
    public fun hasReceiveSms(context: Context): Boolean = granted(context, Manifest.permission.RECEIVE_SMS)
    public fun hasReadSms(context: Context): Boolean = granted(context, Manifest.permission.READ_SMS)

    public fun isNotificationAccessGranted(context: Context): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

    /** Notification access screen for [listener] on API 30+, or the listener list on older versions. */
    public fun notificationAccessSettings(context: Context, listener: Class<*>): Intent =
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(context, listener).flattenToString())
        } else {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        }

    public fun notificationAccessListSettings(): Intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)

    public fun appDetailsSettings(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))

    /**
     * Permissions [feature] needs. Notification access is a special access rather than a runtime
     * permission, so it is reported as [NOTIFICATION_ACCESS].
     */
    public fun requiredFor(feature: Feature): Set<String> = when (feature) {
        Feature.SMS_REALTIME -> setOf(Manifest.permission.RECEIVE_SMS)
        Feature.SMS_HISTORY, Feature.MMS_HISTORY -> setOf(Manifest.permission.READ_SMS)
        Feature.PUSH_REALTIME, Feature.PUSH_RECOVERY, Feature.RCS_REALTIME -> setOf(NOTIFICATION_ACCESS)
        Feature.MMS_REALTIME, Feature.RCS_HISTORY, Feature.BACKGROUND -> emptySet()
    }

    /** Current state of RECEIVE_SMS, READ_SMS and [NOTIFICATION_ACCESS], keyed by permission name. */
    public fun status(context: Context): Map<String, Boolean> = mapOf(
        Manifest.permission.RECEIVE_SMS to hasReceiveSms(context),
        Manifest.permission.READ_SMS to hasReadSms(context),
        NOTIFICATION_ACCESS to isNotificationAccessGranted(context),
    )

    /** Permissions still missing for [features]. */
    public fun missingFor(context: Context, features: Collection<Feature>): Set<String> {
        val st = status(context)
        return features.flatMap { requiredFor(it) }.filter { st[it] != true }.toSet()
    }

    /** Pseudo-permission name for notification access, used by [requiredFor], [status] and [missingFor]. */
    public const val NOTIFICATION_ACCESS: String = "signalkit.permission.NOTIFICATION_ACCESS"

    private fun granted(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
