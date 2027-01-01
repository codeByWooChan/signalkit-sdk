package io.github.codebywoochan.signalkit.collector

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.github.codebywoochan.signalkit.core.SensitiveContentDetector
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Synthetic SMS inbox (content://sms). Ignores the selection and always returns the same rows. */
class FakeSmsProvider : ContentProvider() {
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val c = MatrixCursor(arrayOf("_id", "address", "body", "date", "date_sent"))
        ROWS.forEachIndexed { i, (addr, body) -> c.addRow(arrayOf<Any?>(i + 1L, addr, body, 1_000L + i, 900L + i)) }
        return c
    }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    companion object {
        val ROWS = listOf(
            "1588-0000" to "Card APPROVED 1,000 KRW",
            "1588-0000" to "인증번호 000000 을 입력하세요",
            "010-0000-0000" to "Card APPROVED 2,000 KRW",
            "1588-0000" to "가상보안 안내",
            "1588-0000" to "Card APPROVED 3,000 KRW",
        )
    }
}

/** History reads honor the required sender filter and withhold sensitive messages. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SmsHistoryReaderTest {
    @Before fun provider() { Robolectric.setupContentProvider(FakeSmsProvider::class.java, "sms") }

    private suspend fun read(reader: SmsHistoryReader, filter: (String) -> Boolean): Pair<List<String>, HistoryReadResult> {
        val got = mutableListOf<String>()
        val r = reader.read(0, Long.MAX_VALUE, includeMms = false, batchSize = 2, senderFilter = filter) { b -> b.forEach { got += it.body } }
        return got to r
    }

    @Test fun onlyAllowedSendersAndNoSensitiveMessagesAreDelivered() = runBlocking {
        val (got, r) = read(SmsHistoryReader(ApplicationProvider.getApplicationContext())) { it == "15880000" }
        assertEquals(listOf("Card APPROVED 1,000 KRW", "가상보안 안내", "Card APPROVED 3,000 KRW"), got)
        assertEquals(HistoryReadResult(scanned = 5, delivered = 3, skippedBySender = 1, skippedSensitive = 1), r)
    }

    @Test fun hostKeywordsExtendSensitiveFilter() = runBlocking {
        val reader = SmsHistoryReader(ApplicationProvider.getApplicationContext(), SensitiveContentDetector(listOf("가상보안")))
        val (got, r) = read(reader) { it == "15880000" }
        assertEquals(listOf("Card APPROVED 1,000 KRW", "Card APPROVED 3,000 KRW"), got)
        assertEquals(2, r.skippedSensitive)
    }

    @Test fun filterIsEvaluatedPerRowSoSettingChangesApplyImmediately() = runBlocking {
        var allowed = true
        val (got, _) = read(SmsHistoryReader(ApplicationProvider.getApplicationContext())) { s -> (s == "15880000" && allowed).also { allowed = false } }
        assertEquals(listOf("Card APPROVED 1,000 KRW"), got)   // sender disallowed after the first row
    }

    @Test fun denyAllFilterReadsNothing() = runBlocking {
        val (got, r) = read(SmsHistoryReader(ApplicationProvider.getApplicationContext())) { false }
        assertEquals(emptyList<String>(), got)
        assertEquals(5, r.skippedBySender)
    }
}

/** Inbox that fails if the body column is requested, proving senderCounts never reads bodies. */
class MetadataOnlySmsProvider : ContentProvider() {
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        require(projection != null && "body" !in projection) { "body requested" }
        val c = MatrixCursor(projection)
        FakeSmsProvider.ROWS.forEachIndexed { i, (addr, _) -> c.addRow(projection.map { if (it == "address") addr else 1_000L + i }.toTypedArray()) }
        return c
    }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SenderCountsTest {
    @Test fun countsWithoutReadingBodies() = runBlocking {
        Robolectric.setupContentProvider(MetadataOnlySmsProvider::class.java, "sms")
        val counts = SmsHistoryReader(ApplicationProvider.getApplicationContext()).senderCounts(0, Long.MAX_VALUE, includeMms = false)
        assertEquals(listOf(SenderCount("15880000", 4, 1_004L), SenderCount("01000000000", 1, 1_002L)), counts)
    }
}
