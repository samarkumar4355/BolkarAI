package com.bolkar.copilot

import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bolkar.copilot.ai.AiReasoningEngine
import com.bolkar.copilot.data.AppPreferences
import com.bolkar.copilot.model.ActionType
import com.bolkar.copilot.model.ScreenSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalLatencyBenchmark {
    @Test fun localTimerParsingLatency() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        // Isolated preferences: synthetic benchmark turns never enter the user's history.
        val isolated = object : ContextWrapper(target) {
            override fun getSharedPreferences(name: String, mode: Int) =
                target.getSharedPreferences("benchmark_$name", mode)
        }
        val engine = AiReasoningEngine(AppPreferences(isolated))
        val snapshot = ScreenSnapshot("benchmark", "timer", false, "", emptyList())
        val elapsed = mutableListOf<Long>()
        try {
            repeat(35) { iteration ->
                val start = SystemClock.elapsedRealtimeNanos()
                val result = engine.analyzeAndDecide("set a timer for 5 minutes", snapshot)
                val duration = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000
                assertTrue("Timer must be parsed locally", result.actions.any { it.type == ActionType.SET_TIMER })
                if (iteration >= 5) elapsed.add(duration)
            }
            elapsed.sort()
            val report = "Local timer parsing, n=30, median=${elapsed[14]}ms, p95=${elapsed[28]}ms, max=${elapsed.last()}ms. Includes history persistence; excludes speech and execution."
            Log.i("BolKarBenchmark", report)
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply { putString("stream", report + "\n") })
        } finally {
            isolated.getSharedPreferences("bolkar_copilot_prefs", Context.MODE_PRIVATE).edit().clear().commit()
            isolated.getSharedPreferences("bolkar_secure_store", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }
}
