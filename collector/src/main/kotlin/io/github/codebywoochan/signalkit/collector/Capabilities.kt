package io.github.codebywoochan.signalkit.collector

import android.content.Context
import android.os.Build
import io.github.codebywoochan.signalkit.core.SourcePolicy
import io.github.codebywoochan.signalkit.core.SourceType

/** How well a [Feature] works on the current device. */
public enum class CapabilityStatus {
    /** Works now. */
    SUPPORTED,
    /** The user must grant a runtime permission or special access. */
    PERMISSION_REQUIRED,
    /** Permissions are granted, but the app still needs configuring (allowed sources, switches). */
    USER_SETUP_REQUIRED,
    /** Works with a reduced scope; see [Capability.reason]. */
    LIMITED,
    /** Not possible on this platform with public APIs. */
    UNSUPPORTED,
}

/** A collection feature reported by [Capabilities]. [label] is a short English name. */
public enum class Feature(public val label: String) {
    SMS_REALTIME("Realtime SMS"),
    SMS_HISTORY("SMS history import"),
    MMS_HISTORY("MMS history import"),
    MMS_REALTIME("Realtime MMS"),
    PUSH_REALTIME("Realtime app notifications"),
    PUSH_RECOVERY("Missed notification recovery"),
    RCS_REALTIME("Realtime RCS (chat)"),
    RCS_HISTORY("RCS (chat) history import"),
    BACKGROUND("Background collection"),
}

/**
 * Status of one [feature]. [reason] is a short English explanation. To show localized text,
 * branch on [feature] and [status].
 */
public data class Capability(val feature: Feature, val status: CapabilityStatus, val reason: String)

/** Device and settings state used by [Capabilities.evaluate]. Kept free of Android types so evaluation is unit-testable. */
public data class CapabilityInputs(
    val sdkInt: Int,
    val receiveSms: Boolean,
    val readSms: Boolean,
    val notificationAccess: Boolean,
    val listenerConnected: Boolean,
    val collectionEnabled: Boolean,
    val smsSwitch: Boolean,
    val pushSwitch: Boolean,
    val messagingAppSwitch: Boolean,
    val hasMessagingApp: Boolean,
    val allowedSenders: Int,
    val allowedPackages: Int,
    val batteryExempt: Boolean,
    val isSamsung: Boolean,
)

/**
 * Reports what each [Feature] can do on this device, so a host app can show per-feature guidance.
 * Anything public Android APIs can't do is reported as [CapabilityStatus.UNSUPPORTED] rather than approximated.
 */
public object Capabilities {
    /** Evaluates [i] and returns exactly one [Capability] per [Feature]. */
    public fun evaluate(i: CapabilityInputs): List<Capability> = listOf(
        smsRealtime(i),
        when {
            !i.readSms -> Capability(Feature.SMS_HISTORY, CapabilityStatus.PERMISSION_REQUIRED, "READ_SMS permission required")
            i.allowedSenders == 0 -> Capability(Feature.SMS_HISTORY, CapabilityStatus.USER_SETUP_REQUIRED, "No allowed senders")
            else -> Capability(Feature.SMS_HISTORY, CapabilityStatus.SUPPORTED,
                "Reads only the standard inbox of the default SMS app. Android 17 hides OTP messages from queries for 3 hours")
        },
        if (!i.readSms) Capability(Feature.MMS_HISTORY, CapabilityStatus.PERMISSION_REQUIRED, "READ_SMS permission required")
        else Capability(Feature.MMS_HISTORY, CapabilityStatus.LIMITED, "Reads text parts only (no images or other attachments)"),
        Capability(Feature.MMS_REALTIME, CapabilityStatus.UNSUPPORTED,
            "MMS does not arrive as SMS_RECEIVED. Collect it through messaging app notifications instead"),
        pushRealtime(i),
        if (i.notificationAccess) Capability(Feature.PUSH_RECOVERY, CapabilityStatus.LIMITED,
            "Recovers only notifications still in the shade when the listener reconnects (not dismissed ones or those from before a reboot)")
        else Capability(Feature.PUSH_RECOVERY, CapabilityStatus.PERMISSION_REQUIRED, "Notification access required"),
        when {
            !i.hasMessagingApp -> Capability(Feature.RCS_REALTIME, CapabilityStatus.UNSUPPORTED, "No default messaging app found")
            !i.notificationAccess -> Capability(Feature.RCS_REALTIME, CapabilityStatus.PERMISSION_REQUIRED, "Notification access required")
            !i.messagingAppSwitch -> Capability(Feature.RCS_REALTIME, CapabilityStatus.USER_SETUP_REQUIRED, "Turn on messaging app notification collection")
            else -> Capability(Feature.RCS_REALTIME, CapabilityStatus.LIMITED,
                "Received through messaging app notifications. Muted or hidden chats are missed, and text may be shortened by the notification")
        },
        Capability(Feature.RCS_HISTORY, CapabilityStatus.UNSUPPORTED,
            "RCS is not in the standard SMS provider and has no public query API (vendor-private stores are not used)"),
        when {
            !i.batteryExempt -> Capability(Feature.BACKGROUND, CapabilityStatus.USER_SETUP_REQUIRED,
                "Battery optimization exemption required" + if (i.isSamsung) " (Samsung: add to never-sleeping apps)" else "")
            else -> Capability(Feature.BACKGROUND, CapabilityStatus.LIMITED,
                "After a force stop, collection may pause until the app is opened again. Long-term vendor power management is device-dependent")
        },
    )

    private fun smsRealtime(i: CapabilityInputs) = when {
        !i.receiveSms -> Capability(Feature.SMS_REALTIME, CapabilityStatus.PERMISSION_REQUIRED, "RECEIVE_SMS permission required (may need 'Allow restricted settings')")
        !i.collectionEnabled || !i.smsSwitch -> Capability(Feature.SMS_REALTIME, CapabilityStatus.USER_SETUP_REQUIRED, "Collection or SMS collection is off")
        i.allowedSenders == 0 -> Capability(Feature.SMS_REALTIME, CapabilityStatus.USER_SETUP_REQUIRED, "No allowed senders")
        else -> Capability(Feature.SMS_REALTIME, CapabilityStatus.SUPPORTED, "Regular SMS only (RCS and MMS are separate)")
    }

    private fun pushRealtime(i: CapabilityInputs) = when {
        !i.notificationAccess -> Capability(Feature.PUSH_REALTIME, CapabilityStatus.PERMISSION_REQUIRED, "Notification access required (may need 'Allow restricted settings')")
        !i.collectionEnabled || !i.pushSwitch -> Capability(Feature.PUSH_REALTIME, CapabilityStatus.USER_SETUP_REQUIRED, "Collection or app notification collection is off")
        i.allowedPackages == 0 && !i.messagingAppSwitch -> Capability(Feature.PUSH_REALTIME, CapabilityStatus.USER_SETUP_REQUIRED, "No allowed apps")
        !i.listenerConnected -> Capability(Feature.PUSH_REALTIME, CapabilityStatus.LIMITED, "Access granted but the listener is not connected yet")
        i.sdkInt >= 35 -> Capability(Feature.PUSH_REALTIME, CapabilityStatus.SUPPORTED, "Android hides the text of OTP notifications")
        else -> Capability(Feature.PUSH_REALTIME, CapabilityStatus.SUPPORTED, "Notifications from allowed apps")
    }

    /**
     * Evaluates the current device state. When [policy] is not a [CollectorSettings], the allow-list
     * sizes are unknown, so the allow lists are treated as configured.
     */
    public fun current(context: Context, policy: SourcePolicy): List<Capability> {
        val settings = policy as? CollectorSettings
        return evaluate(CapabilityInputs(
            sdkInt = Build.VERSION.SDK_INT,
            receiveSms = CollectorPermissions.hasReceiveSms(context),
            readSms = CollectorPermissions.hasReadSms(context),
            notificationAccess = CollectorPermissions.isNotificationAccessGranted(context),
            listenerConnected = SignalCollector.listenerConnection.value == ListenerConnection.CONNECTED,
            collectionEnabled = policy.isCollectionEnabled(),
            smsSwitch = policy.isSourceEnabled(SourceType.SMS),
            pushSwitch = policy.isSourceEnabled(SourceType.PUSH),
            messagingAppSwitch = settings?.isMessagingAppEnabled() ?: false,
            hasMessagingApp = runCatching { android.provider.Telephony.Sms.getDefaultSmsPackage(context) }.getOrNull() != null,
            allowedSenders = settings?.allowedSenders()?.size ?: 1,
            allowedPackages = settings?.allowedPackages()?.size ?: 1,
            batteryExempt = BackgroundStatus.isIgnoringBatteryOptimizations(context),
            isSamsung = BackgroundStatus.isSamsung,
        ))
    }
}
