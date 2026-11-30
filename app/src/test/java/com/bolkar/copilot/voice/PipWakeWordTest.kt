package com.bolkar.copilot.voice

import org.junit.Assert.*
import org.junit.Test

class PipWakeWordTest {
    @Test fun wakesOnPipGreeting() {
        assertTrue(WakeWordHelper.matchSingle("Hey PIP!", "PIP").matched)
    }
    @Test fun carriesOneShotCommand() {
        assertEquals("set a timer", WakeWordHelper.matchSingle("Hey PIP, please set a timer", "PIP").command)
    }
    @Test fun pipWorksForExistingCustomNames() {
        assertTrue(WakeWordHelper.matchSingle("Hey PIP", "Nova").matched)
    }
    @Test fun ordinaryConversationDoesNotWakePip() {
        listOf("the pipeline is ready", "I said hey to Pip yesterday", "pip", "hey siri", "walker").forEach {
            assertFalse(it, WakeWordHelper.matchSingle(it, "PIP").matched)
        }
    }
    @Test fun recognizesSpelledName() {
        assertEquals("open maps", WakeWordHelper.matchSingle("Hey P I P open maps", "PIP").command)
    }
    @Test fun recognizesHindiGreeting() {
        assertTrue(WakeWordHelper.matchSingle("हे पिप", "PIP").matched)
    }
}
