package io.github.codebywoochan.signalkit.collector

import android.content.Context
import android.content.SharedPreferences
import android.provider.Telephony
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import io.github.codebywoochan.signalkit.core.SenderNormalizer
import io.github.codebywoochan.signalkit.core.SourcePolicy
import io.github.codebywoochan.signalkit.core.SourceType

/**
 * [SourcePolicy] backed by a private SharedPreferences file, separate from the event database.
 * Holds the collection switches and the allowed apps and senders.
 * Defaults: collection off, nothing allowed, messaging app notifications off.
 *
 * Notifications from the default SMS app have their own switch instead of an allowed-apps entry.
 * Turning it on sends every message notification through the rules, so it stays off until the user opts in.
 */
public class CollectorSettings @JvmOverloads constructor(
    context: Context,
    /** SharedPreferences file name. A different name starts from an empty file; the old file is left as is. */
    public val prefsName: String = PREFS,
) : SourcePolicy {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = appContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    init {
        migrateMessagingAppFromAllowList()
    }

    /** Package of the default SMS app, or null if there is none. */
    public val messagingPackage: String? get() = runCatching { Telephony.Sms.getDefaultSmsPackage(appContext) }.getOrNull()

    override fun isCollectionEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)
    override fun isSourceEnabled(type: SourceType): Boolean = when (type) {
        SourceType.SMS -> prefs.getBoolean(KEY_SMS, true)
        SourceType.PUSH -> prefs.getBoolean(KEY_PUSH, true)
    }

    override fun isPackageAllowed(packageName: String): Boolean =
        if (packageName == messagingPackage) isMessagingAppEnabled() else packageName in allowedPackages()

    override fun isSenderAllowed(normalizedSender: String): Boolean =
        normalizedSender.isNotEmpty() && normalizedSender in allowedSenders()

    public fun setCollectionEnabled(enabled: Boolean): Unit = prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
    public fun setSourceEnabled(type: SourceType, enabled: Boolean): Unit =
        prefs.edit().putBoolean(if (type == SourceType.SMS) KEY_SMS else KEY_PUSH, enabled).apply()

    public fun isMessagingAppEnabled(): Boolean = prefs.getBoolean(KEY_MESSAGING, false)
    public fun setMessagingAppEnabled(enabled: Boolean): Unit = prefs.edit().putBoolean(KEY_MESSAGING, enabled).apply()

    public fun allowedPackages(): Set<String> = prefs.getStringSet(KEY_PACKAGES, emptySet()).orEmpty().toSet()
    public fun allowedSenders(): Set<String> = prefs.getStringSet(KEY_SENDERS, emptySet()).orEmpty().toSet()

    /** The default SMS app is controlled by [setMessagingAppEnabled], so for that package this sets the switch instead. */
    public fun setPackageAllowed(pkg: String, allowed: Boolean) {
        if (pkg.trim() == messagingPackage) setMessagingAppEnabled(allowed) else update(KEY_PACKAGES, pkg.trim(), allowed)
    }

    /**
     * Normalizes [rawSender] and adds it to or removes it from the allowed senders.
     * Returns the normalized number; an empty string means nothing was changed.
     */
    public fun setSenderAllowed(rawSender: String, allowed: Boolean): String {
        val n = SenderNormalizer.normalize(rawSender)
        if (n.isNotEmpty()) update(KEY_SENDERS, n, allowed)
        return n
    }

    private fun update(key: String, value: String, add: Boolean) {
        if (value.isEmpty()) return
        val set = prefs.getStringSet(key, emptySet()).orEmpty().toMutableSet()
        if (add) set += value else set -= value
        prefs.edit().putStringSet(key, set).apply()
    }

    /** Earlier versions kept the default SMS app in the allowed packages. Move it to the dedicated switch; behavior is unchanged. */
    private fun migrateMessagingAppFromAllowList() {
        val pkg = messagingPackage ?: return
        val set = allowedPackages()
        if (pkg in set) {
            prefs.edit().putStringSet(KEY_PACKAGES, set - pkg).putBoolean(KEY_MESSAGING, true).apply()
        }
    }

    public fun clearAll(): Unit = prefs.edit().clear().apply()

    /**
     * Emits on every settings change, for refreshing UI. Each emission is a new counter value, so collectors
     * that skip equal values (such as Compose state) still update.
     */
    public fun changes(): Flow<Int> = callbackFlow {
        var version = 0
        val l = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(++version) }
        prefs.registerOnSharedPreferenceChangeListener(l)
        trySend(version)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(l) }
    }

    public companion object {
        public const val PREFS: String = "signalkit_collector_settings"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_SMS = "sms_enabled"
        private const val KEY_PUSH = "push_enabled"
        private const val KEY_MESSAGING = "messaging_app_enabled"
        private const val KEY_PACKAGES = "allowed_packages"
        private const val KEY_SENDERS = "allowed_senders"
    }
}
