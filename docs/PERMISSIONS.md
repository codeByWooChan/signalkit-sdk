# Permissions and manifest

The SDK's library manifests are **empty**: no permissions, services or receivers are merged into your app. Declare only what you use. Verified in the integration project: a release APK declares exactly the permissions the host declared.

The SDK **never requests** permissions. It reports status and gives you settings intents.

| Feature (`Feature`) | Host declares | User grants |
|---|---|---|
| `SMS_REALTIME` | `RECEIVE_SMS` + `<receiver android:name="io.github.codebywoochan.signalkit.collector.SmsReceiver" android:permission="android.permission.BROADCAST_SMS" android:exported="true">` with `SMS_RECEIVED` filter | `RECEIVE_SMS` |
| `SMS_HISTORY`, `MMS_HISTORY` | `READ_SMS` | `READ_SMS` |
| `PUSH_REALTIME`, `PUSH_RECOVERY` | `<service android:name="io.github.codebywoochan.signalkit.collector.SignalNotificationListener" android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE" android:exported="false">` with the `NotificationListenerService` filter | Notification access in system settings |
| `BACKGROUND` (optional) | `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` if you show the system dialog | battery optimization exemption |
| Rule engine only | nothing | nothing |

You may subclass `SmsReceiver` / `SignalNotificationListener` (both `open`) and declare your subclass instead, e.g. to keep an existing component name. Notification access is bound to the component name.

## Status API
```kotlin
kit.permissionStatus()                                   // Map<String, Boolean>
kit.missingPermissions(Feature.SMS_REALTIME)             // Set<String>
CollectorPermissions.requiredFor(Feature.PUSH_REALTIME)  // {CollectorPermissions.NOTIFICATION_ACCESS}
CollectorPermissions.notificationAccessSettings(context, MyListener::class.java)
```
`NOTIFICATION_ACCESS` is a pseudo-permission string for the special access; it is not a manifest permission.

## Behaviour without permissions
- `initialize` succeeds. SMS works without push and vice versa.
- `SmsHistoryReader.read` / `kit.readHistory` throw `SecurityException` without `READ_SMS` (also if it is revoked mid-read); handle it. Allow-list changes during a read apply from the next row.
- Features show `PERMISSION_REQUIRED` / `USER_SETUP_REQUIRED` in `capabilities()`.

## Platform restrictions you must explain to users
- **Restricted settings (Android 13+):** sideloaded apps may be blocked from notification access and SMS permissions until the user enables "Allow restricted settings" in app info. Observed even for `adb install` on a recent Galaxy device.
- **OTP redaction (Android 15+):** notification text with detected OTP is hidden from untrusted listeners. SignalKit excludes OTP anyway.
- **Android 17 OTP SMS hold:** for apps targeting API 37 or higher, SMS containing a one-time code are withheld for three hours (no `SMS_RECEIVED`, filtered from provider queries). WebOTP-format messages are held for all apps regardless of target. The default SMS app and some companion apps are exempt. See [Android 17 behavior changes](https://developer.android.com/about/versions/17/behavior-changes-all).
- **RCS / chat messages** do not raise `SMS_RECEIVED` and are not in the public SMS provider. Use the messaging app's notifications (push path) if needed. Private vendor providers are deliberately not used.
- Force-stopped apps receive no broadcasts until opened again.
