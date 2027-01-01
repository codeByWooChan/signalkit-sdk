package com.example.collectoronly

import io.github.codebywoochan.signalkit.collector.CollectorSettings
import io.github.codebywoochan.signalkit.collector.SignalCollector
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.SignalSink

/** Receives SMS and push signals from allowed sources without rules or Room; the host handles them. */
fun setup(settings: CollectorSettings, onSignal: (String) -> Unit) {
    SignalCollector.initialize(settings)
    SignalCollector.addSink(SignalSink { signal -> onSignal(signal.sourceType.name); IngestOutcome.STORED })
}
