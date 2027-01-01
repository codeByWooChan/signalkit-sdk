package com.example.storageonly

import androidx.test.core.app.ApplicationProvider
import io.github.codebywoochan.signalkit.collector.SignalCollector
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.Sha256Hasher
import io.github.codebywoochan.signalkit.core.SourceType
import io.github.codebywoochan.signalkit.rules.ConditionGroup
import io.github.codebywoochan.signalkit.rules.FieldSpec
import io.github.codebywoochan.signalkit.rules.FieldType
import io.github.codebywoochan.signalkit.rules.MatchCondition
import io.github.codebywoochan.signalkit.rules.Rule
import io.github.codebywoochan.signalkit.rules.RuleDefinition
import io.github.codebywoochan.signalkit.storage.EventFilter
import io.github.codebywoochan.signalkit.storage.RunOptions
import io.github.codebywoochan.signalkit.storage.SignalReader
import io.github.codebywoochan.signalkit.storage.StoreConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StorageOnlyTest {
    private fun sms(body: String, t: Long) = RawSignal(CollectionPath.SMS_REALTIME, null, null, "15880000", null, body, t, t)

    @Test fun collectorPlusStorageWithoutUmbrella() = runBlocking {
        val (settings, store) = setupStorageOnly(ApplicationProvider.getApplicationContext(),
            StoreConfig(inMemory = true, settingsName = "so_store"), Sha256Hasher)
        settings.setCollectionEnabled(true); settings.setSourceEnabled(SourceType.SMS, true); settings.setSenderAllowed("1588-0000", true)
        store.rules.save(Rule(0, "approval", definition = RuleDefinition(
            condition = ConditionGroup(children = listOf(MatchCondition(value = "APPROVED"))),
            fields = listOf(FieldSpec("amount", FieldType.INTEGER, pattern = "([0-9]+) KRW")))))
        val t = System.currentTimeMillis() - 60_000

        // Preview must not store anything.
        assertEquals(IngestOutcome.STORED, store.preview(sms("Card APPROVED 3000 KRW", t)).expectedOutcome)
        val reader: SignalReader = store
        assertEquals(0, reader.listEvents(EventFilter(), 10).size)

        assertEquals(listOf(IngestOutcome.STORED), SignalCollector.submit(sms("Card APPROVED 3000 KRW", t)))
        // History import run as an explicit user action; the same message is a duplicate.
        assertEquals(IngestOutcome.DUPLICATE, store.accept(sms("Card APPROVED 3000 KRW", t).let {
            RawSignal(CollectionPath.SMS_HISTORY, null, null, it.sender, null, it.body, it.eventTime, it.receivedAt) }, RunOptions(explicitUserAction = true)))
        val e = reader.listEvents(EventFilter(fieldName = "amount", minNumber = 1000.0), 10)
        assertEquals(1, e.size)
        assertTrue(e.single().fields.any { it.name == "amount" && it.value == "3000" })
    }
}
