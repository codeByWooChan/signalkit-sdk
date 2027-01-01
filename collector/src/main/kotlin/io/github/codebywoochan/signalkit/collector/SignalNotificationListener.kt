package io.github.codebywoochan.signalkit.collector

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SourceType
import java.util.concurrent.ConcurrentHashMap

/**
 * Notification listener that collects PUSH signals. Host apps declare it, or a subclass, in their manifest;
 * see the README. The user must grant notification access, and sideloaded apps may first need
 * "Allow restricted settings".
 *
 * - Notifications from packages that aren't allowed are dropped before their content is read.
 * - On connect, notifications still in the shade are reprocessed as PUSH_RECOVERY. Notifications the user
 *   dismissed or the app cancelled can't be recovered.
 * - On disconnect, it asks to be reconnected with requestRebind().
 * - On Android 15 and later the system hides the text of OTP notifications from listeners.
 */
public open class SignalNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        val now = System.currentTimeMillis()
        connected = this
        SignalCollector.setListener(ListenerConnection.CONNECTED)
        runCatching { SignalCollector.events.onListenerConnected(now) }
        recoverActiveNotifications()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (connected === this) connected = null
        SignalCollector.setListener(ListenerConnection.DISCONNECTED)
        runCatching { SignalCollector.events.onListenerDisconnected(System.currentTimeMillis()) }
        try {
            requestRebind(ComponentName(this, javaClass))
        } catch (e: RuntimeException) {
            Log.w(TAG, "requestRebind failed: ${e.javaClass.simpleName}")
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        toSignals(sbn, CollectionPath.PUSH_REALTIME).forEach(SignalCollector::dispatch)
    }

    override fun onDestroy() {
        if (connected === this) connected = null
        super.onDestroy()
    }

    private fun recoverActiveNotifications() {
        val active = try {
            activeNotifications ?: emptyArray()
        } catch (e: RuntimeException) {
            Log.w(TAG, "getActiveNotifications failed: ${e.javaClass.simpleName}")
            emptyArray()
        }
        var dispatched = 0
        for (sbn in active) {
            val signals = toSignals(sbn, CollectionPath.PUSH_RECOVERY)
            signals.forEach(SignalCollector::dispatch)
            dispatched += signals.size
        }
        runCatching { SignalCollector.events.onRecoveryFinished(System.currentTimeMillis(), active.size, dispatched) }
    }

    private fun toSignals(sbn: StatusBarNotification, path: CollectionPath): List<RawSignal> {
        val policy = SignalCollector.policy ?: run { SignalCollector.noteDroppedBeforeInit(); return emptyList() }
        val pkg = sbn.packageName ?: return emptyList()
        if (pkg == packageName) return emptyList()
        // A broken host policy must not crash the listener service; treat it as "not allowed".
        val allowed = runCatching { policy.isCollectionEnabled() && policy.isSourceEnabled(SourceType.PUSH) && policy.isPackageAllowed(pkg) }
            .getOrDefault(false)
        if (!allowed) return emptyList()
        val n = sbn.notification ?: return emptyList()
        if (NotificationContent.shouldSkip(n.flags)) return emptyList()
        val now = System.currentTimeMillis()
        val label = appLabel(this, pkg)
        return NotificationContent.extract(n).map { t ->
            RawSignal(
                path = path,
                sourcePackage = pkg,
                applicationName = label,
                sender = null,
                title = t.title,
                body = t.body,
                // MessagingStyle messages carry their own time; other notifications use the post time.
                eventTime = t.time ?: sbn.postTime,
                receivedAt = now,
                notificationId = sbn.id,
                // One key per MessagingStyle message, so a message that reappears when the notification
                // is updated is deduplicated.
                notificationKey = t.keySuffix?.let { "${sbn.key}#$it" } ?: sbn.key,
            )
        }
    }

    public companion object {
        private const val TAG = "SignalPush"
        private val labels = ConcurrentHashMap<String, String>()
        @Volatile private var connected: SignalNotificationListener? = null

        /**
         * Packages that currently have notifications in the shade, to help the user pick allowed apps.
         * Notification content isn't read. Returns null if no listener is connected.
         */
        public fun activeNotificationPackages(): List<String>? {
            val service = connected ?: return null
            return try {
                service.activeNotifications.orEmpty().mapNotNull { it.packageName }
                    .filter { it != service.packageName }.distinct()
            } catch (e: RuntimeException) {
                null
            }
        }

        /**
         * Diagnostics: structure (lengths and format, no text) of current notifications from packages matching
         * [include]. Useful for checking how a messaging app truncates and groups its notifications.
         * Returns null if no listener is connected.
         */
        public fun describeActiveNotifications(include: (String) -> Boolean): List<ActiveNotificationInfo>? {
            val service = connected ?: return null
            return try {
                service.activeNotifications.orEmpty().filter { include(it.packageName) }.map { sbn ->
                    val n = sbn.notification
                    ActiveNotificationInfo(
                        sbn.packageName, appLabel(service, sbn.packageName), sbn.id, sbn.postTime,
                        NotificationContent.shape(n), !NotificationContent.shouldSkip(n.flags) && NotificationContent.extract(n).isNotEmpty(),
                    )
                }
            } catch (e: RuntimeException) {
                null
            }
        }

        /**
         * Reprocesses notifications still in the shade as PUSH_RECOVERY. Notifications that were already
         * stored are skipped by the storage duplicate key. Returns false if no listener is connected.
         */
        public fun rescanActiveNotifications(): Boolean {
            val service = connected ?: return false
            service.recoverActiveNotifications()
            return true
        }

        /** Application label for [pkg], cached for the process lifetime. Falls back to [pkg]. */
        public fun appLabel(context: Context, pkg: String): String = labels.getOrPut(pkg) {
            try {
                val pm = context.packageManager
                val info = if (Build.VERSION.SDK_INT >= 33) {
                    pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION") pm.getApplicationInfo(pkg, 0)
                }
                pm.getApplicationLabel(info).toString()
            } catch (e: PackageManager.NameNotFoundException) {
                pkg
            }
        }
    }
}
