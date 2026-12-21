package com.ridelink.intercom.transport

import com.ridelink.intercom.audio.AudioSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic tests for the adaptive jitter buffer. Time is measured in
 * pull() calls (one 20 ms frame each), so no wall clock or sleeping is needed.
 */
class JitterBufferTest {

    private fun frame(value: Int): ShortArray = ShortArray(AudioSpec.FRAME_SAMPLES) { value.toShort() }

    private fun assertAllValue(out: ShortArray, value: Int, message: String = "") {
        for (i in out.indices) {
            assertEquals("$message index $i", value.toShort(), out[i])
        }
    }

    @Test
    fun primesForTargetDepthThenPlaysInOrder() {
        val buffer = JitterBuffer(initialDepthFrames = 2)
        val out = ShortArray(AudioSpec.FRAME_SAMPLES) { 12345 }
        assertEquals(40, buffer.targetDelayMs)
        assertEquals(JitterBuffer.PullResult.IDLE, buffer.pull(out))
        assertAllValue(out, 0, "idle pull must be silent")

        assertTrue(buffer.push(100, frame(1000), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PRIME, buffer.pull(out))
        assertAllValue(out, 0, "priming slot must be silent")
        assertEquals(1, buffer.bufferedFrames)

        assertTrue(buffer.push(101, frame(1001)))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertAllValue(out, 1000)
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertAllValue(out, 1001)
        assertEquals(2, buffer.framesPlayed)
        assertEquals(0, buffer.framesConcealed)
        assertEquals(0, buffer.underrunEvents)
    }

    @Test
    fun reordersOutOfOrderPacketsAndDropsDuplicates() {
        val buffer = JitterBuffer(initialDepthFrames = 1)
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)

        assertTrue(buffer.push(0, frame(100), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertAllValue(out, 100)

        // Sequence 2 arrives before 1; a duplicate of 1 must be rejected.
        assertTrue(buffer.push(2, frame(300)))
        assertTrue(buffer.push(1, frame(200)))
        assertFalse("duplicate buffered packet", buffer.push(1, frame(201)))

        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertAllValue(out, 200)
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertAllValue(out, 300)

        assertFalse("late duplicate after playout", buffer.push(1, frame(202)))
        assertEquals(0, buffer.framesConcealed)
        assertEquals(0, buffer.underrunEvents)
        assertTrue("duplicates should be counted: ${buffer.packetsDropped}", buffer.packetsDropped >= 2)
    }

    @Test
    fun lossOfOnePacketTriggersFadeConcealmentThenRecovers() {
        val buffer = JitterBuffer(initialDepthFrames = 1, minDepthFrames = 1, maxDepthFrames = 4)
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)

        assertTrue(buffer.push(0, frame(5000), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertAllValue(out, 5000)

        // Packet 1 is lost; packet 2 is already buffered.
        assertTrue(buffer.push(2, frame(7000)))
        assertEquals(JitterBuffer.PullResult.CONCEALED, buffer.pull(out))
        assertAllValue(out, 2500, "first miss should fade the last frame by 6 dB")
        assertEquals(1, buffer.framesConcealed)
        assertEquals(1, buffer.underrunEvents)
        assertEquals(2, buffer.targetDepthFrames)

        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertAllValue(out, 7000)
        assertEquals(2, buffer.framesPlayed)
        assertEquals(1, buffer.underrunEvents)
    }

    @Test
    fun emptyUnderrunRaisesTargetDepthAndEndsSpurtAfterTimeout() {
        val buffer = JitterBuffer(initialDepthFrames = 1, minDepthFrames = 1, maxDepthFrames = 4)
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)

        assertTrue(buffer.push(0, frame(4000), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertAllValue(out, 4000)

        // Miss 1: faded concealment, raises target depth, counts one underrun burst.
        assertEquals(JitterBuffer.PullResult.CONCEALED, buffer.pull(out))
        assertAllValue(out, 2000)
        assertEquals(2, buffer.targetDepthFrames)
        assertEquals(1, buffer.underrunEvents)

        // Misses 2-4: silence while waiting for in-flight packets.
        repeat(3) {
            assertEquals(JitterBuffer.PullResult.CONCEALED, buffer.pull(out))
            assertAllValue(out, 0)
        }
        assertEquals(1, buffer.underrunEvents)
        assertEquals(4, buffer.framesConcealed)
        assertTrue(buffer.isPlaying)

        // Miss 5: spurt is declared finished.
        assertEquals(JitterBuffer.PullResult.IDLE, buffer.pull(out))
        assertAllValue(out, 0)
        assertFalse(buffer.isPlaying)

        // Next talk spurt primes with the elevated depth (2 -> one silence slot).
        assertTrue(buffer.push(10, frame(9000), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PRIME, buffer.pull(out))
        assertAllValue(out, 0)
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertAllValue(out, 9000)
        assertEquals(2, buffer.framesPlayed)
    }

    @Test
    fun targetDepthStaysWithinMaxDepth() {
        val buffer = JitterBuffer(initialDepthFrames = 4, minDepthFrames = 1, maxDepthFrames = 4)
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)

        assertTrue(buffer.push(0, frame(100), flags = Wire.FLAG_START_OF_SPURT))
        repeat(3) { assertEquals(JitterBuffer.PullResult.PRIME, buffer.pull(out)) }
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertEquals(4, buffer.targetDepthFrames)

        // An underrun cannot push the target beyond maxDepthFrames.
        assertEquals(JitterBuffer.PullResult.CONCEALED, buffer.pull(out))
        assertEquals(4, buffer.targetDepthFrames)
        assertEquals(1, buffer.underrunEvents)
    }

    @Test
    fun startFlagResetsPlayoutAndRejectsOldStarts() {
        val buffer = JitterBuffer(initialDepthFrames = 1)
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)

        assertTrue(buffer.push(0, frame(100), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))

        // A new talk spurt jumps forward: buffer resets immediately to the new start.
        assertTrue(buffer.push(10, frame(110), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertAllValue(out, 110)

        // Delayed START packets from the old spurt must not rewind playout.
        assertFalse(buffer.push(1, frame(101), flags = Wire.FLAG_START_OF_SPURT))
        assertFalse(buffer.push(5, frame(105), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(0, buffer.framesConcealed)
        assertEquals(2, buffer.framesPlayed)
    }

    @Test
    fun duplicateStartForBufferedFrameIsRejected() {
        val buffer = JitterBuffer(initialDepthFrames = 2)
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)

        assertTrue(buffer.push(20, frame(200), flags = Wire.FLAG_START_OF_SPURT))
        assertFalse(buffer.push(20, frame(201), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(1, buffer.bufferedFrames)

        assertEquals(JitterBuffer.PullResult.PRIME, buffer.pull(out))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertAllValue(out, 200)
    }

    @Test
    fun nonStartPacketCanRecoverWhenIdleOnFreshHistory() {
        val buffer = JitterBuffer(initialDepthFrames = 2)
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)

        // START packet was lost, but a fresh buffer accepts the first frame it sees.
        assertTrue(buffer.push(5, frame(555), flags = 0))
        assertEquals(JitterBuffer.PullResult.PRIME, buffer.pull(out))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertAllValue(out, 555)
    }

    @Test
    fun staleTailPacketsAfterSpurtEndAreIgnored() {
        val buffer = JitterBuffer(initialDepthFrames = 1)
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)

        assertTrue(buffer.push(0, frame(100), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        repeat(4) { assertEquals(JitterBuffer.PullResult.CONCEALED, buffer.pull(out)) }
        assertEquals(JitterBuffer.PullResult.IDLE, buffer.pull(out))
        assertFalse(buffer.isPlaying)
        assertEquals(2, buffer.targetDepthFrames) // raised by the underrun burst

        // Frame 1 was lost and frame 0 was the last one actually played; late
        // tail packets 1..6 (relative to the played frame) must not open a ghost spurt.
        assertFalse(buffer.push(1, frame(105), flags = 0))
        assertFalse(buffer.push(6, frame(106), flags = 0))
        // Sequence 7 is clearly a new talk spurt whose START flag was lost.
        assertTrue(buffer.push(7, frame(107), flags = 0))
        assertEquals(JitterBuffer.PullResult.PRIME, buffer.pull(out))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertAllValue(out, 107)
    }

    @Test
    fun largeSequenceGapResynchronisesInsteadOfConcealingForever() {
        val buffer = JitterBuffer(initialDepthFrames = 1)
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)

        assertTrue(buffer.push(0, frame(100), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))

        assertTrue(buffer.push(10, frame(500)))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertAllValue(out, 500)
        assertEquals(2, buffer.framesPlayed)
        assertEquals(0, buffer.framesConcealed)
        assertEquals(0, buffer.underrunEvents)
        assertEquals(1, buffer.targetDepthFrames)
    }

    @Test
    fun goodFramesSlowlyLowerTargetDepth() {
        val buffer = JitterBuffer(initialDepthFrames = 3, minDepthFrames = 1, maxDepthFrames = 4)
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)

        assertTrue(buffer.push(0, frame(0), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PRIME, buffer.pull(out))
        assertEquals(JitterBuffer.PullResult.PRIME, buffer.pull(out))
        assertEquals(3, buffer.targetDepthFrames)

        for (i in 0 until 100) {
            assertTrue(buffer.push(i + 1, frame(i + 1)))
            assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
            assertEquals(i.toShort(), out[0])
            if (i < 99) assertEquals("depth lowered too early at frame $i", 3, buffer.targetDepthFrames)
        }
        assertEquals("100 consecutive good frames should lower depth", 2, buffer.targetDepthFrames)
        assertEquals(100, buffer.framesPlayed)
        assertEquals(0, buffer.framesConcealed)
    }

    @Test
    fun wireEncodedFramesFlowThroughCodecIntoJitterBuffer() {
        val sender = "11111111-2222-3333-4444-555555555555"
        val buffer = JitterBuffer(initialDepthFrames = 1)
        val decodedSamples = ShortArray(AudioSpec.FRAME_SAMPLES)
        val played = ShortArray(AudioSpec.FRAME_SAMPLES)

        val first = ShortArray(AudioSpec.FRAME_SAMPLES) { ((it * 31) - 5000).toShort() }
        val wireFirst = WireCodec.encodeAudio(sender, 7, 1234, Wire.FLAG_START_OF_SPURT, first, first.size)
        val decodedFirst = WireCodec.decodeAudio(wireFirst, wireFirst.size, decodedSamples)!!
        assertEquals(sender, decodedFirst.senderId)
        assertTrue(buffer.push(decodedFirst.sequence, decodedSamples, 0, decodedFirst.flags))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(played))
        assertArrayEquals(first, played)

        val second = ShortArray(AudioSpec.FRAME_SAMPLES) { ((it * -17) + 9000).toShort() }
        val wireSecond = WireCodec.encodeAudio(
            sender,
            8,
            1254,
            Wire.FLAG_RELAYED,
            second,
            second.size,
        )
        val decodedSecond = WireCodec.decodeAudio(wireSecond, wireSecond.size, decodedSamples)!!
        assertTrue(buffer.push(decodedSecond.sequence, decodedSamples, 0, decodedSecond.flags))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(played))
        assertArrayEquals(second, played)
        assertEquals(2, buffer.framesPlayed)
        assertEquals(0, buffer.framesConcealed)
    }

    @Test
    fun resetClearsStateAndSequenceHistory() {
        val buffer = JitterBuffer(initialDepthFrames = 1)
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)
        assertTrue(buffer.push(0, frame(100), flags = Wire.FLAG_START_OF_SPURT))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertTrue(buffer.push(1, frame(200)))

        buffer.reset()
        assertFalse(buffer.isPlaying)
        assertEquals(0, buffer.bufferedFrames)
        assertEquals(JitterBuffer.PullResult.IDLE, buffer.pull(out))

        // After reset there is no stale-tail history, so a non-START frame starts a spurt.
        assertTrue(buffer.push(1, frame(300), flags = 0))
        assertEquals(JitterBuffer.PullResult.PLAYED, buffer.pull(out))
        assertAllValue(out, 300)

        // The old buffered frame (value 200) was discarded by reset.
        assertEquals(JitterBuffer.PullResult.CONCEALED, buffer.pull(out))
    }
}
