package io.github.codebywoochan.signalkit.collector

import android.app.Notification
import android.os.Bundle
import androidx.core.app.NotificationCompat

/** Extracts text from notifications. */
internal object NotificationContent {
    /**
     * [time] is the message's own time for MessagingStyle messages; null means the post time is used.
     * [keySuffix] identifies one message within a MessagingStyle notification; null otherwise.
     */
    data class Text(val title: String?, val body: String, val time: Long? = null, val keySuffix: String? = null)

    /** Only this many of the latest messages in a MessagingStyle notification are processed. */
    const val MAX_MESSAGES = 10

    /**
     * Returns the texts to process from [n].
     * - MessagingStyle: one text per message, with its time and sender name. When a conversation notification
     *   is updated, earlier messages come back with the same key (their timestamp) and are deduplicated
     *   downstream. Earlier messages that were missed are recovered if they are still in the notification.
     * - Otherwise: a single text, taken from the big text, then the InboxStyle lines, then the plain text.
     */
    fun extract(n: Notification): List<Text> {
        val messaging = runCatching { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n) }.getOrNull()
        val messages = messaging?.messages.orEmpty()
        if (messages.isNotEmpty()) {
            val conversation = messaging?.conversationTitle?.toString()
            val fallbackTitle = n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            return messages.takeLast(MAX_MESSAGES).mapNotNull { m ->
                val text = m.text?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val who = m.person?.name?.toString() ?: conversation ?: fallbackTitle
                Text(who?.takeIf { it.isNotBlank() }, text, m.timestamp.takeIf { it > 0 }, "m${m.timestamp}")
            }
        }
        return listOfNotNull(extract(n.extras))
    }

    fun extract(extras: Bundle?): Text? {
        if (extras == null) return null
        val title = extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString() }?.filter { it.isNotBlank() }.orEmpty()
        val body = when {
            !big.isNullOrBlank() -> big
            lines.isNotEmpty() -> lines.joinToString("\n")
            !text.isNullOrBlank() -> text
            else -> return null
        }
        return Text(title?.takeIf { it.isNotBlank() }, body)
    }

    /**
     * Skips group summaries, which repeat the content of their child notifications, and foreground
     * service notifications, which report status rather than events.
     */
    fun shouldSkip(flags: Int): Boolean =
        flags and Notification.FLAG_GROUP_SUMMARY != 0 || flags and Notification.FLAG_FOREGROUND_SERVICE != 0

    /** Structure of [n] without its content, for diagnosing truncated text and grouping. */
    fun shape(n: Notification): NotificationShape {
        val e = n.extras ?: Bundle()
        val messaging = runCatching { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n) }.getOrNull()
        return NotificationShape(
            template = e.getString(Notification.EXTRA_TEMPLATE)?.substringAfterLast('$'),
            category = n.category,
            groupSummary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
            grouped = n.group != null,
            ongoing = n.flags and Notification.FLAG_ONGOING_EVENT != 0,
            titleLength = e.getCharSequence(Notification.EXTRA_TITLE)?.length ?: 0,
            textLength = e.getCharSequence(Notification.EXTRA_TEXT)?.length ?: 0,
            bigTextLength = e.getCharSequence(Notification.EXTRA_BIG_TEXT)?.length ?: 0,
            lineCount = e.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.size ?: 0,
            messageCount = messaging?.messages?.size ?: 0,
            lastMessageLength = messaging?.messages?.lastOrNull()?.text?.length ?: 0,
            hasConversationTitle = messaging?.conversationTitle != null,
        )
    }
}

/** Structure of a notification for diagnostics: lengths and flags only, never its text. */
public data class NotificationShape(
    val template: String?,
    val category: String?,
    val groupSummary: Boolean,
    val grouped: Boolean,
    val ongoing: Boolean,
    val titleLength: Int,
    val textLength: Int,
    val bigTextLength: Int,
    val lineCount: Int,
    val messageCount: Int,
    val lastMessageLength: Int,
    val hasConversationTitle: Boolean,
)

/** Identity, post time and structure of one active notification, for diagnostics. Contains no notification text. */
public data class ActiveNotificationInfo(
    val packageName: String,
    val appLabel: String,
    val id: Int,
    val postTime: Long,
    val shape: NotificationShape,
    val willProcess: Boolean,
)
