package com.ridelink.intercom.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer

class WireProtocolTest {

    private val idA = "11111111-2222-3333-4444-555555555555"
    private val idB = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"

    private fun sampleFrame(size: Int = 320): ShortArray = ShortArray(size) {
        (((it * 131) % 40_000) - 20_000).toShort()
    }

    // ---------------------------------------------------------------- audio

    @Test
    fun audioPacketRoundTripsAndUsesDocumentedHeaderLayout() {
        val samples = sampleFrame()
        val flags = Wire.FLAG_START_OF_SPURT or Wire.FLAG_RELAYED
        val bytes = WireCodec.encodeAudio(idA, 0x01020304, 0x11223344, flags, samples, samples.size)

        assertEquals(Wire.AUDIO_HEADER_BYTES + 640, bytes.size)
        assertEquals('R'.code.toByte(), bytes[0])
        assertEquals('L'.code.toByte(), bytes[1])
        assertEquals(Wire.VERSION.toByte(), bytes[2])
        assertEquals(flags.toByte(), bytes[3])
        assertEquals(0x01020304, ByteBuffer.wrap(bytes, 20, 4).int)
        assertEquals(0x11223344, ByteBuffer.wrap(bytes, 24, 4).int)
        assertEquals(640, ByteBuffer.wrap(bytes, 28, 2).short.toInt() and 0xFFFF)

        val out = ShortArray(320)
        val decoded = WireCodec.decodeAudio(bytes, bytes.size, out)
        assertNotNull(decoded)
        decoded!!
        assertEquals(idA, decoded.senderId)
        assertEquals(0x01020304, decoded.sequence)
        assertEquals(0x11223344, decoded.timestampMs)
        assertEquals(flags, decoded.flags)
        assertEquals(320, decoded.sampleCount)
        assertArrayEquals(samples, out)
    }

    @Test
    fun audioPacketSupportsPartialPayloadsAndIgnoresTrailingDatagramBytes() {
        val samples = sampleFrame()
        val bytes = WireCodec.encodeAudio(idA, 42, 99, 0, samples, 100)
        assertEquals(Wire.AUDIO_HEADER_BYTES + 200, bytes.size)

        val padded = ByteArray(bytes.size + 5)
        System.arraycopy(bytes, 0, padded, 0, bytes.size)
        val out = ShortArray(320) { 777 }
        val decoded = WireCodec.decodeAudio(padded, padded.size, out)
        assertNotNull(decoded)
        assertEquals(100, decoded!!.sampleCount)
        for (i in 0 until 100) assertEquals(samples[i], out[i])
        assertEquals(777, out[100].toInt())
    }

    @Test
    fun audioDecoderRejectsMalformedOrOversizedPackets() {
        val good = WireCodec.encodeAudio(idA, 1, 2, 0, sampleFrame(), 320)
        val out = ShortArray(640)

        fun mutated(block: (ByteArray) -> Unit): ByteArray = good.copyOf().also(block)

        assertNull("null buffer", WireCodec.decodeAudio(good, 0, out))
        assertNull("short header", WireCodec.decodeAudio(good, 29, out))
        assertNull("bad magic", WireCodec.decodeAudio(mutated { it[0] = 0 }, good.size, out))
        assertNull("bad version", WireCodec.decodeAudio(mutated { it[2] = 2 }, good.size, out))
        assertNull("zero payload", WireCodec.decodeAudio(mutated { it[28] = 0; it[29] = 0 }, good.size, out))
        assertNull("odd payload", WireCodec.decodeAudio(mutated { it[28] = 0x02; it[29] = 0x7F }, good.size, out))
        assertNull("payload past datagram", WireCodec.decodeAudio(good, good.size - 1, out))
        assertNull("output too small", WireCodec.decodeAudio(good, good.size, ShortArray(319)))

        // Header claims 1282 payload bytes, which exceeds MAX_AUDIO_PAYLOAD_BYTES (1280).
        val oversized = ByteArray(Wire.AUDIO_HEADER_BYTES + 1282)
        System.arraycopy(good, 0, oversized, 0, Wire.AUDIO_HEADER_BYTES)
        oversized[28] = 0x05
        oversized[29] = 0x02
        assertNull("oversized payload", WireCodec.decodeAudio(oversized, oversized.size, out))

        try {
            WireCodec.encodeAudio(idA, 1, 2, 0, ShortArray(10), 0)
            fail("expected IllegalArgumentException for zero samples")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            WireCodec.encodeAudio(idA, 1, 2, 0, ShortArray(Wire.MAX_SAMPLES_PER_PACKET + 1), Wire.MAX_SAMPLES_PER_PACKET + 1)
            fail("expected IllegalArgumentException for too many samples")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    // --------------------------------------------------------------- beacon

    @Test
    fun beaconRoundTripsAndTruncatesNamesWithinUtf8Limit() {
        val beacon = BeaconInfo(idA, "Rider One", 47801, 47800, isRelay = true)
        val bytes = WireCodec.encodeBeacon(beacon)
        val decoded = WireCodec.decodeBeacon(bytes, bytes.size)
        assertEquals(beacon, decoded)

        val longAscii = BeaconInfo(idB, "A".repeat(100), 1234, 4321, isRelay = false)
        val asciiBytes = WireCodec.encodeBeacon(longAscii)
        assertEquals(29 + Wire.MAX_NAME_BYTES, asciiBytes.size)
        val asciiDecoded = WireCodec.decodeBeacon(asciiBytes, asciiBytes.size)!!
        assertEquals("A".repeat(Wire.MAX_NAME_BYTES), asciiDecoded.displayName)
        assertFalse(asciiDecoded.isRelay)

        // A 4-byte emoji must never be split across the 40-byte TXT/name limit.
        val emojiName = "Rider" + "🏍".repeat(20)
        val emojiBytes = WireCodec.encodeBeacon(BeaconInfo(idB, emojiName, 47801, 47800, isRelay = false))
        assertTrue(emojiBytes.size <= 29 + Wire.MAX_NAME_BYTES)
        val emojiDecoded = WireCodec.decodeBeacon(emojiBytes, emojiBytes.size)!!
        assertEquals("Rider" + "🏍".repeat(8), emojiDecoded.displayName)
        assertEquals(5 + 8 * 4, emojiDecoded.displayName.toByteArray(Charsets.UTF_8).size)

        val exact = "🏍".repeat(10)
        val exactBytes = WireCodec.encodeBeacon(BeaconInfo(idB, exact, 47801, 47800, isRelay = false))
        assertEquals(29 + 40, exactBytes.size)
        assertEquals(exact, WireCodec.decodeBeacon(exactBytes, exactBytes.size)!!.displayName)
    }

    @Test
    fun beaconDecoderRejectsCorruptInput() {
        val good = WireCodec.encodeBeacon(BeaconInfo(idA, "Rider", 47801, 47800, isRelay = true))
        fun mutated(block: (ByteArray) -> Unit): ByteArray = good.copyOf().also(block)

        assertNull(WireCodec.decodeBeacon(good, 28))
        assertNull(WireCodec.decodeBeacon(mutated { it[0] = 0 }, good.size))
        assertNull(WireCodec.decodeBeacon(mutated { it[2] = 9 }, good.size))
        assertNull(WireCodec.decodeBeacon(mutated { it[28] = 41 }, good.size))
        assertNull(WireCodec.decodeBeacon(mutated { it[28] = 10 }, good.size)) // name length past datagram
        assertNull(WireCodec.decodeBeacon(mutated { it[20] = 0; it[21] = 0; it[22] = 0; it[23] = 0 }, good.size))
        assertNull(
            WireCodec.decodeBeacon(
                mutated {
                    it[24] = 0x00; it[25] = 0x00; it[26] = 0x00; it[27] = 0x00
                },
                good.size,
            ),
        )
    }

    // -------------------------------------------------------------- control

    @Test
    fun everyControlMessageRoundTrips() {
        val messages = listOf(
            ControlMessage.Hello(idA, "Rider One", 47800, isRelay = true),
            ControlMessage.Hello(idB, "", 1, isRelay = false),
            ControlMessage.Ping,
            ControlMessage.Pong,
            ControlMessage.TalkState(true),
            ControlMessage.TalkState(false),
            ControlMessage.MuteState(true),
            ControlMessage.MuteState(false),
            ControlMessage.PeerJoined(idB, "Rider Two", isRelay = false),
            ControlMessage.PeerJoined(idA, "Relay Host", isRelay = true),
            ControlMessage.PeerLeft(idB),
            ControlMessage.Bye,
        )
        for (message in messages) {
            val encoded = WireCodec.encodeControl(message)
            val decoded = WireCodec.decodeControl(encoded, encoded.size)
            assertEquals("roundtrip failed for $message", message, decoded)
        }
    }

    @Test
    fun controlCodecTruncatesNamesAndRejectsMalformedFrames() {
        val hello = WireCodec.encodeControl(ControlMessage.Hello(idA, "H".repeat(80), 47800, false))
        val decodedHello = WireCodec.decodeControl(hello) as ControlMessage.Hello
        assertEquals("H".repeat(Wire.MAX_NAME_BYTES), decodedHello.name)
        assertEquals(idA, decodedHello.nodeId)
        assertEquals(47800, decodedHello.audioPort)

        val joined = WireCodec.encodeControl(ControlMessage.PeerJoined(idB, "J".repeat(80), true))
        val decodedJoined = WireCodec.decodeControl(joined) as ControlMessage.PeerJoined
        assertEquals("J".repeat(Wire.MAX_NAME_BYTES), decodedJoined.name)
        assertEquals(idB, decodedJoined.peerId)
        assertTrue(decodedJoined.isRelay)

        assertNull(WireCodec.decodeControl(ByteArray(0), 0))
        assertNull(WireCodec.decodeControl(byteArrayOf(99), 1))
        val valid = listOf(
            WireCodec.encodeControl(ControlMessage.Hello(idA, "Rider", 47800, true)),
            WireCodec.encodeControl(ControlMessage.Ping),
            WireCodec.encodeControl(ControlMessage.TalkState(true)),
            WireCodec.encodeControl(ControlMessage.MuteState(true)),
            WireCodec.encodeControl(ControlMessage.PeerJoined(idB, "Two", false)),
            WireCodec.encodeControl(ControlMessage.PeerLeft(idB)),
            WireCodec.encodeControl(ControlMessage.Bye),
        )
        for (encoded in valid) {
            assertNull("truncated frame should fail: size=${encoded.size}", WireCodec.decodeControl(encoded, encoded.size - 1))
            assertNull("zero length should fail", WireCodec.decodeControl(encoded, 0))
        }
        // A TalkState with a trailing byte must be rejected (exact length check).
        val talk = WireCodec.encodeControl(ControlMessage.TalkState(true))
        assertNull(WireCodec.decodeControl(talk + byteArrayOf(1)))
    }

    // ------------------------------------------------------------- framing

    @Test
    fun tcpControlFramingRoundTrips() {
        val payload = WireCodec.encodeControl(ControlMessage.PeerJoined(idB, "Rider Two", false))
        val framed = WireCodec.frameTcpPayload(payload)
        assertEquals(payload.size, ByteBuffer.wrap(framed, 0, 4).int)

        val read = WireCodec.readTcpFrame(DataInputStream(ByteArrayInputStream(framed)))
        assertArrayEquals(payload, read)

        val out = ByteArrayOutputStream()
        WireCodec.writeTcpFrame(out, payload)
        assertArrayEquals(framed, out.toByteArray())

        // Multiple frames in one stream are read in order.
        val two = ByteArrayOutputStream().apply {
            write(WireCodec.frameTcp(ControlMessage.Ping))
            write(WireCodec.frameTcp(ControlMessage.Pong))
        }.toByteArray()
        val input = DataInputStream(ByteArrayInputStream(two))
        assertArrayEquals(WireCodec.encodeControl(ControlMessage.Ping), WireCodec.readTcpFrame(input))
        assertArrayEquals(WireCodec.encodeControl(ControlMessage.Pong), WireCodec.readTcpFrame(input))
        try {
            WireCodec.readTcpFrame(input)
            fail("expected EOF")
        } catch (_: EOFException) {
            // expected
        }
    }

    @Test
    fun tcpFramingRejectsInvalidLengths() {
        for (badLength in listOf(0, -1, Wire.MAX_CONTROL_FRAME_BYTES + 1)) {
            val bytes = ByteBuffer.allocate(4).putInt(badLength).array()
            try {
                WireCodec.readTcpFrame(DataInputStream(ByteArrayInputStream(bytes)))
                fail("expected IOException for length $badLength")
            } catch (_: IOException) {
                // expected
            }
        }
    }

    @Test
    fun rfcommFramingRoundTripsAndValidatesLength() {
        val payload = WireCodec.encodeControl(ControlMessage.Hello(idA, "Rider", 47800, false))
        val framed = WireCodec.frameRfcomm(Wire.RFCOMM_KIND_CONTROL, payload)
        assertEquals(3 + payload.size, framed.size)
        assertEquals(Wire.RFCOMM_KIND_CONTROL.toByte(), framed[0])
        assertEquals(payload.size, ((framed[1].toInt() and 0xFF) shl 8) or (framed[2].toInt() and 0xFF))

        val stream = ByteArrayOutputStream().apply {
            write(framed)
            write(WireCodec.frameRfcomm(Wire.RFCOMM_KIND_AUDIO, WireCodec.encodeAudio(idA, 5, 6, 0, sampleFrame(100), 100)))
        }.toByteArray()
        val input = DataInputStream(ByteArrayInputStream(stream))
        val (kind1, payload1) = WireCodec.readRfcommFrame(input)
        assertEquals(Wire.RFCOMM_KIND_CONTROL, kind1)
        assertArrayEquals(payload, payload1)
        val (kind2, payload2) = WireCodec.readRfcommFrame(input)
        assertEquals(Wire.RFCOMM_KIND_AUDIO, kind2)
        assertEquals(Wire.AUDIO_HEADER_BYTES + 200, payload2.size)

        // Zero-length RFCOMM frame is invalid.
        val bad = byteArrayOf(Wire.RFCOMM_KIND_CONTROL.toByte(), 0, 0, 1)
        try {
            WireCodec.readRfcommFrame(DataInputStream(ByteArrayInputStream(bad)))
            fail("expected IOException")
        } catch (_: IOException) {
            // expected
        }
        // Kind byte with binary 0xFF is still read as a positive int.
        val highKind = byteArrayOf(0xFF.toByte(), 0, 1, 0x7F)
        val (kind, body) = WireCodec.readRfcommFrame(DataInputStream(ByteArrayInputStream(highKind)))
        assertEquals(255, kind)
        assertArrayEquals(byteArrayOf(0x7F), body)
    }

    @Test
    fun utf8TruncationNeverSplitsCodePoints() {
        assertEquals("", String(WireCodec.truncateUtf8("Rider", 0), Charsets.UTF_8))
        assertEquals("Rider", String(WireCodec.truncateUtf8("Rider", 5), Charsets.UTF_8))
        assertEquals("Ride", String(WireCodec.truncateUtf8("Rider", 4), Charsets.UTF_8))

        val emoji = "Rider" + "🏍".repeat(5)
        val truncated = WireCodec.truncateUtf8(emoji, 12)
        assertEquals("Rider🏍", String(truncated, Charsets.UTF_8))
        assertEquals(9, truncated.size)
        assertFalse(String(truncated, Charsets.UTF_8).contains('\uFFFD'))
    }
}
