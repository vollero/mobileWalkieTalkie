package io.github.vollero.outingradio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

internal const val SAMPLES = 320
internal const val SAMPLE_RATE = 16000
internal const val FRAME_BYTES = 8 + SAMPLES * 2

internal fun audioFrame(samples: ShortArray, time: Long): ByteArray =
    ByteBuffer.allocate(FRAME_BYTES).apply {
        putLong(time)
        order(ByteOrder.LITTLE_ENDIAN)
        asShortBuffer().put(samples)
    }.array()

/** Receives 20 ms frames, serialized with grant and mute events on the service looper. */
internal class VoiceGate(
    private val command: (String) -> Unit,
    private val transmit: (ByteArray) -> Unit,
    private val busyTone: () -> Unit
) {
    private enum class Phase { READY, WAITING, TALKING, BLOCKED }
    private var phase = Phase.READY
    private val buffered = ArrayDeque<ByteArray>()
    private var quiet = 0
    private var onset = 0
    private var speechFrames = 0
    private var floor = 100.0

    fun frame(samples: ShortArray, time: Long) {
        val rms = sqrt(samples.sumOf { it.toDouble() * it } / samples.size)
        val voiced = rms > maxOf(480.0, floor * 3)
        if (!voiced && phase == Phase.READY) floor += 0.02 * (rms - floor)
        quiet = if (voiced) 0 else (quiet + 1).coerceAtMost(35)
        when (phase) {
            Phase.READY -> {
                buffered.addLast(audioFrame(samples, time))
                if (buffered.size > 15) buffered.removeFirst()
                onset = if (voiced) onset + 1 else 0
                if (onset >= 2) {
                    phase = Phase.WAITING
                    command("claim")
                }
            }
            Phase.WAITING -> {
                buffered.addLast(audioFrame(samples, time))
                if (buffered.size >= 45) {
                    command("release")
                    block()
                }
            }
            Phase.TALKING -> {
                transmit(audioFrame(samples, time))
                speechFrames++
                if (quiet >= 35 || speechFrames >= 1500) {
                    command("release")
                    if (quiet >= 35) reset() else block()
                }
            }
            Phase.BLOCKED -> if (quiet >= 35) reset()
        }
    }

    fun grant() {
        if (phase != Phase.WAITING) return
        phase = Phase.TALKING
        buffered.forEach(transmit)
        buffered.clear()
    }

    fun denied() {
        if (phase == Phase.WAITING) {
            block()
            busyTone()
        }
    }

    fun block() {
        buffered.clear()
        phase = Phase.BLOCKED
        quiet = 0
    }

    fun reset() {
        buffered.clear()
        phase = Phase.READY
        onset = 0
        speechFrames = 0
        quiet = 0
    }
}
