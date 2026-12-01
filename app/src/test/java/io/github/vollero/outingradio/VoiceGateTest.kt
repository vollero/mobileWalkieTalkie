package io.github.vollero.outingradio

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class VoiceGateTest {
    private val commands = mutableListOf<String>()
    private val sent = mutableListOf<Long>()
    private var beeps = 0
    private var time = 0L
    private val gate = VoiceGate(commands::add, { sent.add(ByteBuffer.wrap(it).long) }, { beeps++ })
    private fun feed(n: Int, loud: Boolean) = repeat(n) {
        time += 20
        gate.frame(ShortArray(SAMPLES) { if (loud) 2000 else 0 }, time)
    }
    @Test fun preservesOnsetAndReleasesOnPause() {
        feed(20,false); feed(2,true); feed(3,true)
        assertEquals(listOf("claim"), commands)
        assertTrue(sent.isEmpty())
        gate.grant()
        assertEquals(160L, sent.first())
        assertEquals(time,sent.last())
        feed(35,false)
        assertEquals(listOf("claim","release"), commands)
    }
    @Test fun busyIsOncePerUtterance() {
        feed(2,true); gate.denied(); gate.denied(); feed(80,true)
        assertEquals(1,beeps); assertEquals(1,commands.size)
        feed(35,false); feed(2,true)
        assertEquals(2,commands.size); assertTrue(sent.isEmpty())
    }
    @Test fun longSpeechAndMissingGrantAreBounded() {
        feed(2,true); gate.grant(); feed(1550,true)
        assertEquals(listOf("claim","release"),commands)
        feed(35,false); feed(100,true); gate.grant()
        assertEquals(listOf("claim","release","claim","release"),commands)
    }
    @Test fun disconnectedFramesAreDiscarded() {
        feed(2,true); gate.reset(); gate.grant()
        assertTrue(sent.isEmpty()); feed(10,false); assertTrue(sent.isEmpty())
    }
}
