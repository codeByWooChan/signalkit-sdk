package io.github.codebywoochan.signalkit.collector

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.Telephony
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SenderNormalizer
import io.github.codebywoochan.signalkit.core.SensitiveContentDetector

/** Counts from [SmsHistoryReader.read]. Contains no message content. */
public data class HistoryReadResult(
    /** Messages scanned, SMS and MMS. */
    val scanned: Int,
    /** Messages passed to `onBatch`. */
    val delivered: Int,
    /** Messages whose sender didn't pass `senderFilter`; their bodies were not read. */
    val skippedBySender: Int,
    /** Messages withheld as sensitive (OTP, verification code, password). */
    val skippedSensitive: Int,
)

/**
 * Reads the SMS inbox. Requires READ_SMS; use it only for imports the user starts explicitly.
 * - SMS: `content://sms/inbox`
 * - Long messages and MMS: `content://mms/inbox`, text parts only; images and other attachments are not read.
 *
 * Message bodies are only handed to the caller in memory; this class stores nothing. Queries are blocking
 * ContentResolver calls made on the calling dispatcher, so call from a background dispatcher such as
 * `Dispatchers.IO`.
 *
 * Android 17 hides OTP messages from provider queries for three hours after they arrive. They would be
 * withheld as sensitive anyway.
 */
public class SmsHistoryReader(
    context: Context,
    /** Messages it flags are not passed to the caller. Defaults to the built-in OTP and password patterns. */
    private val sensitive: SensitiveContentDetector = SensitiveContentDetector(),
) {
    private val resolver: ContentResolver = context.applicationContext.contentResolver

    /** Number of inbox messages in the range, for progress display. Throws SecurityException without READ_SMS. */
    public fun count(fromInclusive: Long, toExclusive: Long, includeMms: Boolean): Int {
        var n = queryCount(Telephony.Sms.Inbox.CONTENT_URI, "date >= ? AND date < ?", arrayOf("$fromInclusive", "$toExclusive"))
        if (includeMms) {
            n += queryCount(Telephony.Mms.Inbox.CONTENT_URI, "date >= ? AND date < ?",
                arrayOf("${fromInclusive / 1000}", "${(toExclusive + 999) / 1000}"))
        }
        return n
    }

    /**
     * Passes inbox messages received from [fromInclusive] up to, but not including, [toExclusive] to [onBatch],
     * [batchSize] at a time: SMS oldest first, then MMS oldest first. Stops promptly when the coroutine is cancelled.
     * Throws SecurityException without READ_SMS.
     *
     * @param senderFilter required. Only messages whose normalized sender passes are read, for SMS and MMS
     *   alike; usually `policy::isSenderAllowed`. It is called per row, so allow-list changes during a read
     *   apply immediately. Pass `{ true }` only for features that deliberately scan every sender, and prefer
     *   [senderCounts] when bodies aren't needed.
     * @param onProgress called with the scanned count every 50 messages and once at the end.
     * @return counts only. Sensitive messages are not delivered; they are counted in
     *   [HistoryReadResult.skippedSensitive].
     */
    public suspend fun read(
        fromInclusive: Long,
        toExclusive: Long,
        includeMms: Boolean,
        batchSize: Int = 100,
        senderFilter: (String) -> Boolean,
        onProgress: (scanned: Int) -> Unit = {},
        onBatch: suspend (List<RawSignal>) -> Unit,
    ): HistoryReadResult {
        var scanned = 0
        var delivered = 0
        var skippedSender = 0
        var skippedSensitive = 0
        val batch = ArrayList<RawSignal>(batchSize)
        suspend fun emit(force: Boolean) {
            if (batch.isNotEmpty() && (force || batch.size >= batchSize)) {
                delivered += batch.size
                onBatch(ArrayList(batch)); batch.clear()
            }
        }
        val now = System.currentTimeMillis()
        resolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.DATE_SENT),
            "date >= ? AND date < ?", arrayOf("$fromInclusive", "$toExclusive"), "date ASC, _id ASC",
        )?.use { c ->
            val iAddr = c.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
            val iBody = c.getColumnIndexOrThrow(Telephony.Sms.BODY)
            val iDate = c.getColumnIndexOrThrow(Telephony.Sms.DATE)
            val iSent = c.getColumnIndexOrThrow(Telephony.Sms.DATE_SENT)
            while (c.moveToNext()) {
                currentCoroutineContext().ensureActive()
                scanned++
                if (scanned % 50 == 0) onProgress(scanned)
                val sender = SenderNormalizer.normalize(c.getString(iAddr))
                if (sender.isEmpty() || !senderFilter(sender)) { skippedSender++; continue }
                val body = c.getString(iBody) ?: continue
                if (sensitive.isSensitive(body)) { skippedSensitive++; continue }
                val received = c.getLong(iDate)
                // Prefer date_sent: it matches the service center timestamp that realtime SMS use as event time.
                val sent = c.getLong(iSent).takeIf { it > 0 } ?: received
                batch += RawSignal(CollectionPath.SMS_HISTORY, null, null, sender, null, body, sent, now)
                emit(false)
            }
        }
        if (includeMms) readMms(fromInclusive, toExclusive, senderFilter, now,
            onScanned = { scanned++; if (scanned % 50 == 0) onProgress(scanned) },
            onSkipped = { bySender -> if (bySender) skippedSender++ else skippedSensitive++ }) {
            batch += it; emit(false)
        }
        emit(true)
        onProgress(scanned)
        return HistoryReadResult(scanned, delivered, skippedSender, skippedSensitive)
    }

    /**
     * Counts messages and the latest received time per normalized sender, most frequent first. Only the address
     * and date columns are queried; message bodies are never read. Use this instead of [read] for features that
     * scan every sender, such as a sender picker. Throws SecurityException without READ_SMS.
     */
    public suspend fun senderCounts(fromInclusive: Long, toExclusive: Long, includeMms: Boolean): List<SenderCount> {
        val counts = HashMap<String, IntArray>()
        val last = HashMap<String, Long>()
        fun add(sender: String, at: Long) {
            if (sender.isEmpty()) return
            counts.getOrPut(sender) { IntArray(1) }[0]++
            if (at > (last[sender] ?: 0L)) last[sender] = at
        }
        resolver.query(
            Telephony.Sms.Inbox.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.DATE),
            "date >= ? AND date < ?", arrayOf("$fromInclusive", "$toExclusive"), null,
        )?.use { c ->
            while (c.moveToNext()) {
                currentCoroutineContext().ensureActive()
                add(SenderNormalizer.normalize(c.getString(0)), c.getLong(1))
            }
        }
        if (includeMms) {
            resolver.query(
                Telephony.Mms.Inbox.CONTENT_URI, arrayOf(Telephony.Mms._ID, Telephony.Mms.DATE),
                "date >= ? AND date < ?", arrayOf("${fromInclusive / 1000}", "${(toExclusive + 999) / 1000}"), null,
            )?.use { c ->
                while (c.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    val at = c.getLong(1) * 1000
                    if (at in fromInclusive until toExclusive) add(SenderNormalizer.normalize(mmsSender(c.getLong(0))), at)
                }
            }
        }
        return counts.map { (k, v) -> SenderCount(k, v[0], last[k] ?: 0L) }.sortedByDescending { it.count }
    }

    private suspend fun readMms(
        from: Long, to: Long, senderFilter: (String) -> Boolean, now: Long,
        onScanned: () -> Unit, onSkipped: (bySender: Boolean) -> Unit, onMessage: suspend (RawSignal) -> Unit,
    ) {
        resolver.query(
            Telephony.Mms.Inbox.CONTENT_URI, arrayOf(Telephony.Mms._ID, Telephony.Mms.DATE, Telephony.Mms.DATE_SENT),
            "date >= ? AND date < ?", arrayOf("${from / 1000}", "${(to + 999) / 1000}"), "date ASC, _id ASC",
        )?.use { c ->
            while (c.moveToNext()) {
                currentCoroutineContext().ensureActive()
                onScanned()
                val id = c.getLong(0)
                val received = c.getLong(1) * 1000
                if (received < from || received >= to) continue
                val sender = SenderNormalizer.normalize(mmsSender(id))
                if (sender.isEmpty() || !senderFilter(sender)) { onSkipped(true); continue }
                val text = mmsText(id)?.takeIf { it.isNotBlank() } ?: continue
                if (sensitive.isSensitive(text)) { onSkipped(false); continue }
                val sent = c.getLong(2).takeIf { it > 0 }?.times(1000) ?: received
                onMessage(RawSignal(CollectionPath.SMS_HISTORY, null, null, sender, null, text, sent, now))
            }
        }
    }

    private fun mmsSender(id: Long): String? =
        resolver.query(Uri.parse("content://mms/$id/addr"), arrayOf("address", "type"), "type = 137", null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }

    private fun mmsText(id: Long): String? =
        resolver.query(Uri.parse("content://mms/part"), arrayOf("_id", "ct", "text"), "mid = ? AND ct = 'text/plain'", arrayOf("$id"), "_id ASC")
            ?.use { c ->
                buildString { while (c.moveToNext()) c.getString(2)?.let { append(it) } }
            }

    private fun queryCount(uri: Uri, selection: String, args: Array<String>): Int =
        resolver.query(uri, arrayOf("_id"), selection, args, null)?.use(Cursor::getCount) ?: 0
}

/** Message count and latest received time for one sender. Metadata only. */
public data class SenderCount(val sender: String, val count: Int, val lastAt: Long)
