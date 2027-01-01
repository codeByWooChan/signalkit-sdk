package com.example.signalkit.integration

import android.app.Application
import io.github.codebywoochan.signalkit.SignalKit
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.KeyHasher
import io.github.codebywoochan.signalkit.core.RawSignal
import io.github.codebywoochan.signalkit.core.SignalSink
import io.github.codebywoochan.signalkit.storage.StoreConfig
import java.util.Collections

/** In-memory stand-in for a host app's own storage. */
object MemorySink : SignalSink {
    val received: MutableList<String> = Collections.synchronizedList(mutableListOf())
    override suspend fun accept(signal: RawSignal): IngestOutcome {
        received += "${signal.sourceType}:${signal.body.length}" // Length only; never keep the message body.
        return IngestOutcome.STORED
    }
}

open class IntegrationApp : Application() {
    /** Overridden in tests: Robolectric has no Android Keystore, so the default hasher cannot be used. */
    protected open fun hasher(): KeyHasher? = null

    override fun onCreate() {
        super.onCreate()
        // Non-default names so this app never shares data with another SignalKit app on the device.
        SignalKit.initialize(this) {
            collectorSettingsName = "it_collector"
            useStorage(StoreConfig(databaseName = "it-signals.db", settingsName = "it_store", keystoreAlias = "it_dedup_v1"), hasher())
            addSink(MemorySink)
            defaultRules(Scenarios.cardRule)
        }
    }
}
