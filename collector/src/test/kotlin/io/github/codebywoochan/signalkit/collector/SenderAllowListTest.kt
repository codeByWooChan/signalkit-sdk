@file:OptIn(io.github.codebywoochan.signalkit.core.SignalKitTestingApi::class)

package io.github.codebywoochan.signalkit.collector

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SenderNormalizer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/** Synthetic inbox with alphanumeric sender IDs that share their digits. */
class AlphanumericSmsProvider : ContentProvider() {
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val c = MatrixCursor(arrayOf("_id", "address", "body", "date", "date_sent"))
        listOf("BANK123", "SHOP123", "123").forEachIndexed { i, addr -> c.addRow(arrayOf<Any?>(i + 1L, addr, "from $addr", 1_000L + i, 900L + i)) }
        return c
    }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}

/** Allowing one alphanumeric sender ID must not admit another ID, or a number, with the same digits. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SenderAllowListTest {
    private lateinit var settings: CollectorSettings

    @Before fun setUp() {
        SignalCollector.resetForTesting()
        settings = CollectorSettings(ApplicationProvider.getApplicationContext())
        settings.setCollectionEnabled(true)
        assertEquals("bank123", settings.setSenderAllowed("BANK123", true))
    }

    @Test fun allowListKeepsAlphanumericIdsApart() {
        assertTrue(settings.isSenderAllowed(SenderNormalizer.normalize("BANK123")))
        assertTrue(settings.isSenderAllowed(SenderNormalizer.normalize("bank123")))
        assertFalse(settings.isSenderAllowed(SenderNormalizer.normalize("SHOP123")))
        assertFalse(settings.isSenderAllowed(SenderNormalizer.normalize("123")))
    }

    @Test fun realtimeGateDropsOtherSendersWithTheSameDigits() = runBlocking {
        val delivered = Collections.synchronizedList(mutableListOf<String>())
        SignalCollector.initialize(settings)
        SignalCollector.addSink { delivered += it.body; IngestOutcome.STORED }
        for (raw in listOf("BANK123", "SHOP123", "123")) {
            SignalCollector.submit(RawSignal(CollectionPath.SMS_REALTIME, null, null, SenderNormalizer.normalize(raw), null, "from $raw", 1_000, 2_000))
        }
        assertEquals(listOf("from BANK123"), delivered)
    }

    @Test fun historyImportDropsOtherSendersWithTheSameDigits() = runBlocking {
        Robolectric.setupContentProvider(AlphanumericSmsProvider::class.java, "sms")
        val got = mutableListOf<String>()
        val r = SmsHistoryReader(ApplicationProvider.getApplicationContext())
            .read(0, Long.MAX_VALUE, includeMms = false, senderFilter = settings::isSenderAllowed) { b -> b.forEach { got += it.body } }
        assertEquals(listOf("from BANK123"), got)
        assertEquals(2, r.skippedBySender)
    }
}
