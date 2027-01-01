package io.github.codebywoochan.signalkit.testing

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import io.github.codebywoochan.signalkit.core.IngestOutcome
import io.github.codebywoochan.signalkit.core.Sha256Hasher
import io.github.codebywoochan.signalkit.storage.StoreConfig
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Synthetic benchmarks on Robolectric. JVM numbers are not representative of a real device.
 * Run with: ./gradlew :testing:testDebugUnitTest -Dbench=true
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PerformanceBenchTest {
    private val out = StringBuilder()
    private fun emit(s: String) { println(s); out.appendLine(s) }
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private fun cfg() = StoreConfig(databaseName = "bench.db", settingsName = "bench_settings")

    @Test fun benchIngest() = runBlocking {
        assumeTrue(System.getProperty("bench") == "true")
        emit("Environment: Robolectric (JVM), SHA-256 hasher, file database")
        for ((events, rules) in listOf(1_000 to 10, 1_000 to 50, 1_000 to 100, 10_000 to 10, 10_000 to 100)) {
            ctx.deleteDatabase("bench.db")
            val b = SyntheticBench(ctx, Sha256Hasher, cfg())
            b.seedRules(rules)
            val (lat, outcomes) = b.ingest(events)
            emit("events=$events rules=$rules: ${SyntheticBench.format(lat)} outcomes=$outcomes")
            val again = b.reingest(events, 200)
            emit("  re-ingest 200: $again")
            assertEquals(200, again[IngestOutcome.DUPLICATE])
            assertEquals(events, b.eventCount())
        }
        File("build/bench-jvm-ingest.txt").writeText(out.toString())
    }

    @Test fun benchSearch() = runBlocking {
        assumeTrue(System.getProperty("bench") == "true")
        ctx.deleteDatabase("bench.db")
        val b = SyntheticBench(ctx, Sha256Hasher, cfg())
        b.seedRules(10)
        for (n in listOf(1_000, 9_000, 90_000)) {
            b.bulkInsert(n)
            val q = b.queries().entries.joinToString(", ") { "${it.key} %.1fms".format(it.value) }
            emit("search over ${b.eventCount()} events: $q")
        }
        File("build/bench-jvm-search.txt").writeText(out.toString())
    }

    @Test(expected = IllegalArgumentException::class)
    fun refusesUserDatabase() { SyntheticBench(ctx, Sha256Hasher, StoreConfig()) }
}
