package com.ridelink.intercom.transport

import com.ridelink.intercom.audio.AudioSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the Pillion 1-to-1 low-latency jitter profile: 20 ms initial
 * target (max 40 ms), 40 good frames before shrinking, 3-miss spurt end and a
 * 4 ms linear edge fade. Legacy JitterBuffer defaults stay untouched.
 */
class PillionJitterBufferTest {

    private fun frame(value: Int): ShortArray = ShortArray(AudioSpec.FRAME_SAMPLES) { value.toShort() }

    @Test
    fun pillionProfileStartsAt20msAndPlaysFirstFrameImmediately() {
        val buffer = JitterBuffer.pillion()
        assertEquals(1, buffer.targetDepthFrames)
        assertEquals(20, buffer.targetDelayMs)

        val out = ShortArray(AudioSpec.FRAME_SAMPLES) { 12345 }
        assertEquals(JitterBuffer.PullResult.IDLE, buffer.pull(out))
        assertTrue(out.all { it.toInt() == 0 })

        assertTrue(buffer.push(0, frame(1000), flags = Wire.FLAG_START_OF_SPURT))
        // Target depth 1 means no priming frame: the very next pull plays audio.
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertTrue(out.all { it.toInt() == 1000 })
        assertEquals(0, buffer.underrunEvents)
    }

    @Test
    fun underrunExpandsTargetTo40msOnceAndNeverBeyond() {
        val buffer = JitterBuffer.pillion()
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)

        assertTrue(buffer.push(0, frame(1000), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))

        // Buffer drains: first miss raises depth to 2 (40 ms) and conceals.
        assertEquals(JitterBuffer.PullResult.CONCEALED, buffer.pull(out))
        assertEquals(1, buffer.underrunEvents)
        assertEquals(2, buffer.targetDepthFrames)
        assertEquals(40, buffer.targetDelayMs)

        // Two more concealed frames, then the spurt ends after 3 misses.
        assertEquals(JitterBuffer.PullResult.CONCEALED, buffer.pull(out))
        assertEquals(JitterBuffer.PullResult.CONCEALED, buffer.pull(out))
        assertEquals(JitterBuffer.PullResult.IDLE, buffer.pull(out))
        assertTrue(out.all { it.toInt() == 0 })

        // Start a new spurt at target depth 2: one priming frame, then play.
        assertTrue(buffer.push(100, frame(2000), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PRIME, buffer.pull(out))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertTrue(out.all { it.toInt() == 2000 })

        // Another underrun must not push the target past 2 frames (40 ms).
        assertEquals(JitterBuffer.PullResult.CONCEALED, buffer.pull(out))
        assertEquals(2, buffer.targetDepthFrames)
        assertEquals(40, buffer.targetDelayMs)
        assertEquals(2, buffer.underrunEvents)
    }

    @Test
    fun targetDepthDropsBackTo20msAfter40ConsecutiveGoodFrames() {
        val buffer = JitterBuffer.pillion()
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)

        // Force target depth to 2 via one underrun, then drain the spurt out.
        assertTrue(buffer.push(0, frame(1), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertEquals(JitterBuffer.PullResult.CONCEALED, buffer.pull(out))
        assertEquals(2, buffer.targetDepthFrames)
        while (buffer.isPlaying) buffer.pull(out)
        assertEquals(JitterBuffer.PullResult.IDLE, buffer.pull(out))

        // New spurt at depth 2: PRIME + first PLAYED frame (good #1).
        assertTrue(buffer.push(200, frame(2), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PRIME, buffer.pull(out))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertEquals(2, buffer.targetDepthFrames)

        // 38 more played frames -> 39 total: still depth 2.
        for (i in 1..38) {
            assertTrue(buffer.push(200 + i, frame(10 + i)))
            assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        }
        assertEquals("39 good frames is not enough", 2, buffer.targetDepthFrames)

        // 40th good frame lowers the target back to one 20 ms frame.
        assertTrue(buffer.push(200 + 39, frame(99)))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertEquals(1, buffer.targetDepthFrames)
        assertEquals(20, buffer.targetDelayMs)
    }

    @Test
    fun firstConcealmentFadesLastFrameLinearlyOver4ms() {
        val buffer = JitterBuffer.pillion()
        val out = ShortArray(AudioSpec.FRAME_SAMPLES) { 777 }

        val constant = frame(10_000)
        assertTrue(buffer.push(0, constant, flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertTrue(out.all { it.toInt() == 10_000 })

        // Empty pull -> first concealment uses the 4 ms linear edge fade.
        // 4 ms at 16 kHz = 64 samples: gain ramps 1 -> 0, then exact silence.
        assertEquals(JitterBuffer.PullResult.CONCEALED, buffer.pull(out))
        val fadeSamples = 64
        assertEquals(64 * AudioSpec.FRAME_SAMPLES / 320, fadeSamples)
        assertEquals(10_000, out[0].toInt())
        assertEquals((10_000 * (1f - 1f / fadeSamples)).toInt(), out[1].toInt())
        assertEquals((10_000 * (1f - 32f / fadeSamples)).toInt(), out[32].toInt())
        assertEquals((10_000 * (1f - 63f / fadeSamples)).toInt(), out[63].toInt())
        assertTrue("samples after the fade must be zero", out.copyOfRange(fadeSamples, out.size).all { it.toInt() == 0 })

        // Subsequent concealment frames are plain silence, never a replay.
        assertEquals(JitterBuffer.PullResult.CONCEALED, buffer.pull(out))
        assertTrue(out.all { it.toInt() == 0 })
    }

    @Test
    fun legacyDefaultBufferKeepsOldDepthMisfireAndReplayBehaviour() {
        val legacy = JitterBuffer()
        assertEquals(2, legacy.targetDepthFrames)
        assertEquals(40, legacy.targetDelayMs)
        assertEquals(4, legacy.maxDepthFrames)

        val out = ShortArray(AudioSpec.FRAME_SAMPLES)
        assertTrue(legacy.push(0, frame(4000), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PRIME, legacy.pull(out))
        assertEquals(JitterBuffer.PullResult.PLAYED, legacy.pull(out))

        // Legacy default: 4 concealed misses before the spurt ends, and the
        // first miss replays the last frame at -6 dB (half amplitude).
        assertEquals(JitterBuffer.PullResult.CONCEALED, legacy.pull(out))
        assertTrue(out.all { it.toInt() == 2000 })
        assertEquals(1, legacy.underrunEvents)
        assertEquals(3, legacy.targetDepthFrames)

        assertEquals(JitterBuffer.PullResult.CONCEALED, legacy.pull(out)) // miss 2
        assertEquals(JitterBuffer.PullResult.CONCEALED, legacy.pull(out)) // miss 3
        assertEquals(JitterBuffer.PullResult.CONCEALED, legacy.pull(out)) // miss 4
        assertEquals(JitterBuffer.PullResult.IDLE, legacy.pull(out)) // miss 5 ends spurt
    }
}
