package com.example.signalkit.integration

import androidx.test.core.app.ApplicationProvider
import io.github.codebywoochan.signalkit.core.KeyHasher
import io.github.codebywoochan.signalkit.core.Sha256Hasher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class TestIntegrationApp : IntegrationApp() {
    override fun hasher(): KeyHasher = Sha256Hasher
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestIntegrationApp::class)
class ScenariosTest {
    @Test fun allScenariosPass() = runBlocking {
        val results = Scenarios.runAll(ApplicationProvider.getApplicationContext(), this)
        results.forEach { println("${if (it.pass) "PASS" else "FAIL"} ${it.no}. ${it.name} — ${it.detail}") }
        val failed = results.filter { !it.pass }
        assertTrue("Failed: $failed", failed.isEmpty())
        assertTrue(results.size == 17)
    }
}
