package com.example.signalkit.integration

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Runs the synthetic scenarios on launch and shows the results on screen and in logcat (tag SKIT_IT). */
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = TextView(this).apply { setPadding(32, 96, 32, 32) }
        setContentView(ScrollView(this).apply { addView(text) })
        scope.launch {
            val results = withContext(Dispatchers.IO) { Scenarios.runAll(applicationContext, scope) }
            val lines = results.map { "${if (it.pass) "PASS" else "FAIL"} ${it.no}. ${it.name} — ${it.detail}" }
            lines.forEach { Log.i("SKIT_IT", it) }
            Log.i("SKIT_IT", "SUMMARY pass=${results.count { it.pass }}/${results.size}")
            text.text = lines.joinToString("\n") + "\n\n${results.count { it.pass }}/${results.size} passed"
        }
    }
}
