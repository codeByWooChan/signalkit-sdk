package io.github.codebywoochan.signalkit.collector

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SmsMessage
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SenderNormalizer

/**
 * Receives new SMS (SMS_RECEIVED). Host apps declare it, or a subclass, in their manifest together with
 * the RECEIVE_SMS permission. Sideloaded apps may first need "Allow restricted settings".
 *
 * Senders that aren't allowed are dropped before processing starts. For the rest, goAsync() keeps the
 * process alive until all sinks finish. The system allows about 10 seconds, so processing stops at
 * [DEADLINE_MS] and the overrun is reported through [CollectorEvents.onDispatchFailed].
 *
 * MMS and RCS (chat) messages don't arrive through this broadcast.
 */
public open class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val policy = SignalCollector.policy ?: run { SignalCollector.noteDroppedBeforeInit(); return }
        // A broken host policy must not crash the receiver; treat it as "not allowed" (same as the collector gate).
        val enabled = runCatching { policy.isCollectionEnabled() && policy.isSourceEnabled(io.github.codebywoochan.signalkit.core.SourceType.SMS) }
            .getOrDefault(false)
        if (!enabled) return
        val messages = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)?.filterNotNull().orEmpty()
        } catch (e: RuntimeException) {
            Log.w(TAG, "PDU parse failed: ${e.javaClass.simpleName}")
            return
        }
        val now = System.currentTimeMillis()
        val signals = SmsAssembler.assemble(messages.map { it.toPart() }, now)
            .filter { runCatching { policy.isSenderAllowed(it.sender!!) }.getOrDefault(false) }
        if (signals.isEmpty()) return

        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                if (!SignalCollector.dispatchWithDeadline(signals, DEADLINE_MS)) Log.w(TAG, "SMS processing deadline exceeded")
            } finally {
                pending.finish()
            }
        }
    }

    private fun SmsMessage.toPart() = SmsAssembler.Part(originatingAddress, messageBody, timestampMillis)

    public companion object {
        private const val TAG = "SignalSms"
        /** Time budget for one SMS broadcast, leaving headroom below the ~10-second goAsync limit. */
        public const val DEADLINE_MS: Long = 8_000
    }
}

/** Joins the PDUs of one broadcast into one message per normalized sender. Pure logic, no Android types. */
internal object SmsAssembler {
    internal data class Part(val address: String?, val body: String?, val timestampMillis: Long)

    internal fun assemble(parts: List<Part>, receivedAt: Long): List<RawSignal> =
        parts.groupBy { SenderNormalizer.normalize(it.address) }
            .filterKeys { it.isNotEmpty() }
            .map { (sender, list) ->
                RawSignal(
                    path = CollectionPath.SMS_REALTIME,
                    sourcePackage = null,
                    applicationName = null,
                    sender = sender,
                    title = null,
                    body = list.joinToString("") { it.body.orEmpty() },
                    eventTime = list.first().timestampMillis.takeIf { it > 0 } ?: receivedAt,
                    receivedAt = receivedAt,
                )
            }
}
