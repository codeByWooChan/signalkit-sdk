@file:OptIn(io.github.codebywoochan.signalkit.core.SignalKitTestingApi::class)

package io.github.codebywoochan.signalkit

import android.Manifest
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import io.github.codebywoochan.signalkit.collector.CollectorSettings
import io.github.codebywoochan.signalkit.collector.CapabilityStatus
import io.github.codebywoochan.signalkit.collector.Feature
import io.github.codebywoochan.signalkit.core.CollectionPath
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.Sha256Hasher
import io.github.codebywoochan.signalkit.core.SignalSink
import io.github.codebywoochan.signalkit.core.SourcePolicy
import io.github.codebywoochan.signalkit.rules.ConditionGroup
import io.github.codebywoochan.signalkit.rules.MatchCondition
import io.github.codebywoochan.signalkit.rules.Rule
import io.github.codebywoochan.signalkit.rules.RuleDefinition
import io.github.codebywoochan.signalkit.storage.EventFilter
import io.github.codebywoochan.signalkit.storage.StoreConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.Collections

/** Initialization, configuration and switching stores, using synthetic Korean messages. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SignalKitTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private fun sms(body: String, t: Long = System.currentTimeMillis() - 60_000) =
        RawSignal(CollectionPath.SMS_REALTIME, null, null, "15880000", null, body, t, t)

    private suspend fun SignalKit.enableAll(word: String = "승인") {
        settings!!.setCollectionEnabled(true)
        settings!!.setSenderAllowed("1588-0000", true)
        store?.rules?.save(Rule(0, word, definition = RuleDefinition(condition = ConditionGroup(children = listOf(MatchCondition(value = word))))))
    }

    @Before fun reset() = SignalKit.resetForTesting()
    @After fun after() = SignalKit.resetForTesting()

    @Test fun defaultConfigKeepsLegacyNames() {
        val kit = SignalKit.initialize(ctx) { useStorage(hasher = Sha256Hasher) }
        assertEquals("signalkit_collector_settings", kit.settings!!.prefsName)
        assertEquals(StoreConfig("signalkit.db", "signalkit_storage_settings", "signalkit_dedup_hmac_v1"), kit.store!!.config)
        assertEquals(CollectorSettings.PREFS, kit.settings!!.prefsName)
    }

    @Test fun duplicateInitializeReturnsSameInstance() {
        val a = SignalKit.initialize(ctx) { useStorage(hasher = Sha256Hasher) }
        val b = SignalKit.initialize(ctx) { /* ignored */ }
        assertSame(a, b)
        assertSame(a, SignalKit.get())
    }

    @Test fun collectionOnlyWithoutStorage() = runBlocking {
        val received = Collections.synchronizedList(mutableListOf<RawSignal>())
        val kit = SignalKit.initialize(ctx) { addSink { received += it; IngestOutcome.STORED } }
        assertNull(kit.store)
        kit.enableAll()
        assertEquals(listOf(IngestOutcome.STORED), kit.submit(sms("가상 승인 1,000원")))
        assertEquals(1, received.size)
    }

    @Test fun hostSinkAndSdkStorageBothReceive() = runBlocking {
        val hostDb = Collections.synchronizedList(mutableListOf<String>())
        val kit = SignalKit.initialize(ctx) {
            useStorage(StoreConfig(inMemory = true, settingsName = "t1"), Sha256Hasher)
            addSink { s -> hostDb += s.body; IngestOutcome.STORED }
        }
        kit.enableAll()
        assertEquals(listOf(IngestOutcome.STORED, IngestOutcome.STORED), kit.submit(sms("승인 2,000원")))
        assertEquals(1, kit.store!!.listEvents(EventFilter(), 10).size)
        assertEquals(1, hostDb.size)
    }

    @Test fun customConfigIsIsolatedAndDefaultDataSurvives() = runBlocking {
        val first = SignalKit.initialize(ctx) { useStorage(hasher = Sha256Hasher) }
        first.enableAll()
        first.submit(sms("승인 3,000원"))
        assertEquals(1, first.store!!.listEvents(EventFilter(), 10).size)

        SignalKit.resetForTesting() // restart with different names
        val custom = SignalKit.initialize(ctx) {
            collectorSettingsName = "custom_collector"
            useStorage(StoreConfig(databaseName = "custom.db", settingsName = "custom_store", keystoreAlias = "custom_alias"), Sha256Hasher)
        }
        assertEquals(0, custom.store!!.listEvents(EventFilter(), 10).size)
        assertTrue("a new settings file starts with collection off", !custom.settings!!.isCollectionEnabled())

        SignalKit.resetForTesting() // back to the defaults: earlier data is still there
        val back = SignalKit.initialize(ctx) { useStorage(hasher = Sha256Hasher) }
        assertEquals(1, back.store!!.listEvents(EventFilter(), 10).size)
        assertTrue(back.settings!!.isCollectionEnabled())
    }

    @Test fun processRecreationKeepsDedupAndData() = runBlocking {
        val k1 = SignalKit.initialize(ctx) { useStorage(StoreConfig(databaseName = "recreate.db", settingsName = "r"), Sha256Hasher) }
        k1.enableAll()
        val s = sms("승인 4,000원")
        assertEquals(IngestOutcome.STORED, k1.submit(s).single())
        SignalKit.resetForTesting()
        val k2 = SignalKit.initialize(ctx) { useStorage(StoreConfig(databaseName = "recreate.db", settingsName = "r"), Sha256Hasher) }
        assertEquals(IngestOutcome.DUPLICATE, k2.submit(s).single())
        assertEquals(1, k2.store!!.listEvents(EventFilter(), 10).size)
    }

    @Test fun customPolicyWithoutCollectorSettings() = runBlocking {
        val policy = object : SourcePolicy {
            override fun isCollectionEnabled() = true
            override fun isPackageAllowed(packageName: String) = false
            override fun isSenderAllowed(normalizedSender: String) = normalizedSender == "15880000"
        }
        val kit = SignalKit.initialize(ctx) { this.policy = policy; useStorage(StoreConfig(inMemory = true, settingsName = "p"), Sha256Hasher) }
        assertNull(kit.settings)
        kit.store!!.rules.save(Rule(0, "승인", definition = RuleDefinition(condition = ConditionGroup(children = listOf(MatchCondition(value = "승인"))))))
        assertEquals(IngestOutcome.STORED, kit.submit(sms("승인 5,000원")).single())
        assertEquals(IngestOutcome.NOT_ALLOWED,
            kit.submit(RawSignal(CollectionPath.SMS_REALTIME, null, null, "01000000000", null, "승인 1원", 1, 1)).single())
    }

    @Test fun partialPermissionsAreReported() {
        Shadows.shadowOf(ctx as android.app.Application).grantPermissions(Manifest.permission.RECEIVE_SMS)
        val kit = SignalKit.initialize(ctx) { useStorage(StoreConfig(inMemory = true, settingsName = "c"), Sha256Hasher) }
        kit.settings!!.setCollectionEnabled(true); kit.settings!!.setSenderAllowed("1588-0000", true)
        val caps = kit.capabilities().associateBy { it.feature }
        assertEquals(CapabilityStatus.SUPPORTED, caps[Feature.SMS_REALTIME]!!.status)
        assertEquals(CapabilityStatus.PERMISSION_REQUIRED, caps[Feature.SMS_HISTORY]!!.status)
        assertEquals(CapabilityStatus.PERMISSION_REQUIRED, caps[Feature.PUSH_REALTIME]!!.status)
        assertEquals(CapabilityStatus.UNSUPPORTED, caps[Feature.RCS_HISTORY]!!.status)
    }

    @Test fun concurrentReceiveAndReprocessStoresOnce() = runBlocking {
        val kit = SignalKit.initialize(ctx) { useStorage(StoreConfig(inMemory = true, settingsName = "x"), Sha256Hasher) }
        kit.enableAll()
        val s = sms("승인 6,000원")
        val results = (0 until 30).map { async(Dispatchers.Default) { kit.submit(s).single() } }.awaitAll()
        assertEquals(1, results.count { it == IngestOutcome.STORED })
        assertEquals(29, results.count { it == IngestOutcome.DUPLICATE })
    }

    @Test fun getBeforeInitializeFailsClearly() {
        assertNull(SignalKit.getOrNull())
        try { SignalKit.get(); org.junit.Assert.fail() } catch (e: IllegalStateException) { assertNotNull(e.message) }
    }

    @Test fun sinkRegistrationAfterInitialize() = runBlocking {
        val kit = SignalKit.initialize(ctx)
        kit.enableAll()
        val seen = Collections.synchronizedList(mutableListOf<Int>())
        val reg = kit.addSink(SignalSink { seen += 1; IngestOutcome.STORED })
        kit.submit(sms("a")); reg.close(); kit.submit(sms("b"))
        assertEquals(1, seen.size)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SignalKitApiTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val rule = Rule(0, "가상 기본 규칙", definition = RuleDefinition(condition = ConditionGroup(children = listOf(MatchCondition(value = "승인")))))

    @Before fun reset() = SignalKit.resetForTesting()
    @After fun after() = SignalKit.resetForTesting()

    @Test fun defaultRulesAreCreatedOnceAcrossRestarts() = runBlocking {
        val cfg = StoreConfig(databaseName = "defaults.db", settingsName = "d")
        val k1 = SignalKit.initialize(ctx) { useStorage(cfg, Sha256Hasher); defaultRules(rule) }
        assertEquals(SignalKitState.READY, k1.awaitReady())
        SignalKit.resetForTesting()
        val k2 = SignalKit.initialize(ctx) { useStorage(cfg, Sha256Hasher); defaultRules(rule) }
        assertEquals(SignalKitState.READY, k2.awaitReady())
        assertEquals(1, k2.store!!.rules.allRules().count { it.name == "가상 기본 규칙" })
    }

    @Test fun readerAndManagerSplit() {
        val kit = SignalKit.initialize(ctx) { useStorage(StoreConfig(inMemory = true, settingsName = "rm"), Sha256Hasher) }
        val reader: io.github.codebywoochan.signalkit.storage.SignalReader = kit.reader!!
        val manager: io.github.codebywoochan.signalkit.storage.SignalManager = kit.manager!!
        assertTrue(manager.retentionDays > 0)
        assertSame(kit.store, reader)
        assertSame(kit.store, manager)
    }

    @Test fun collectionToggleAndPermissionStatus() {
        val kit = SignalKit.initialize(ctx)
        assertTrue(SignalKit.isInitialized)
        kit.setCollectionEnabled(true); assertTrue(kit.isCollectionEnabled)
        kit.setCollectionEnabled(false); assertTrue(!kit.isCollectionEnabled)
        val missing = kit.missingPermissions(io.github.codebywoochan.signalkit.collector.Feature.SMS_REALTIME,
            io.github.codebywoochan.signalkit.collector.Feature.PUSH_REALTIME)
        assertEquals(setOf(Manifest.permission.RECEIVE_SMS, io.github.codebywoochan.signalkit.collector.CollectorPermissions.NOTIFICATION_ACCESS), missing)
        assertEquals(3, kit.permissionStatus().size)
    }

    @Test fun customPolicyCannotToggleThroughKit() {
        val kit = SignalKit.initialize(ctx) { policy = object : SourcePolicy {
            override fun isCollectionEnabled() = true
            override fun isPackageAllowed(packageName: String) = true
            override fun isSenderAllowed(normalizedSender: String) = true
        } }
        try { kit.setCollectionEnabled(false); org.junit.Assert.fail() } catch (e: IllegalStateException) { assertNotNull(e.message) }
    }
}
