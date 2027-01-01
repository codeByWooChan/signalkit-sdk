package com.example.storageonly

import android.content.Context
import io.github.codebywoochan.signalkit.collector.CollectorSettings
import io.github.codebywoochan.signalkit.collector.SignalCollector
import io.github.codebywoochan.signalkit.core.KeyHasher
import io.github.codebywoochan.signalkit.storage.SignalStore
import io.github.codebywoochan.signalkit.storage.StoreConfig

/** Wires the collector to SDK storage without the SignalKit entry point. */
fun setupStorageOnly(context: Context, config: StoreConfig, hasher: KeyHasher? = null): Pair<CollectorSettings, SignalStore> {
    val settings = CollectorSettings(context, "so_collector")
    val store = if (hasher == null) SignalStore.create(context, settings, config) else SignalStore.create(context, settings, config, hasher)
    SignalCollector.initialize(settings)
    SignalCollector.addSink(store) // SignalStore is itself a SignalSink.
    return settings to store
}
