package com.example.rulesonly

import org.junit.Assert.assertEquals
import org.junit.Test

class ParcelTest {
    @Test fun extracts() = assertEquals("123456", trackingOf("Parcel DELIVERED TRACK123456"))
    @Test fun jsonRoundTrip() = assertEquals(parcelRule.definition, roundTrip().definition)
}

class MatchedOnJvmTest {
    @org.junit.Test fun evaluateWithoutAndroidOrCoroutines() {
        val sink = io.github.codebywoochan.signalkit.rules.MatchedSignalSink(listOf(parcelRule.copy(id = 5))) { }
        val signal = io.github.codebywoochan.signalkit.core.RawSignal(io.github.codebywoochan.signalkit.core.CollectionPath.PUSH_REALTIME,
            "com.example.parcel", "Parcel", null, "Parcel", "Parcel DELIVERED TRACK123456", 1L, 2L, 1, "k")
        val e = sink.evaluate(signal)!!
        org.junit.Assert.assertEquals("123456", e.matches.single().field("tracking")!!.text)
        org.junit.Assert.assertEquals(5L, e.matches.single().ruleId)
    }
}
