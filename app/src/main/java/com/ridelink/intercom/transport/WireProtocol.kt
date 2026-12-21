package com.ridelink.intercom.transport

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.UUID

/**
 * Binary wire protocol shared by Wi-Fi UDP audio, TCP control and Bluetooth
 * RFCOMM. All multi-byte integers are big-endian ("network byte order").
 *
 * Audio datagram (30-byte header + PCM16 payload):
 *   0..1   magic 'R' 'L'
 *   2      version (1)
 *   3      flags (FLAG_*)
 *   4..19  sender UUID (MSB, LSB)
 *   20..23 sequence number (frames sent in talk spurts, wraps)
 *   24..27 sender timestamp in ms (wraps every ~49 days; diagnostics only)
 *   28..29 payload length in bytes (unsigned)
 *   30..   PCM16 samples
 */
object Wire {
    const val VERSION = 1
    const val AUDIO_HEADER_BYTES = 30
    const val AUDIO_MAGIC_0 = 0x52 // 'R'
    const val AUDIO_MAGIC_1 = 0x4C // 'L'
    const val BEACON_MAGIC_0 = 0x52 // 'R'
    const val BEACON_MAGIC_1 = 0x42 // 'B'

    const val MAX_SAMPLES_PER_PACKET = 640        // 40 ms at 16 kHz
    const val MAX_AUDIO_PAYLOAD_BYTES = MAX_SAMPLES_PER_PACKET * 2
    const val MAX_NAME_BYTES = 40
    const val MAX_CONTROL_FRAME_BYTES = 2048

    /** First audio frame after silence; receiver resets its jitter buffer. */
    const val FLAG_START_OF_SPURT = 0x01
    /** Packet was rebroadcast by a hotspot relay host. */
    const val FLAG_RELAYED = 0x02
    /** Relay host marker in beacons / control HELLO. */
    const val FLAG_RELAY_NODE = 0x01

    // TCP control port / UDP audio port / UDP beacon port.
    const val DEFAULT_CONTROL_PORT = 47801
    const val DEFAULT_AUDIO_PORT = 47800
    const val DEFAULT_BEACON_PORT = 47802
    const val NSD_SERVICE_TYPE = "_ridelink._udp."

    // Bluetooth RFCOMM transport frame kinds.
    const val RFCOMM_KIND_CONTROL = 1
    const val RFCOMM_KIND_AUDIO = 2

    // Control message type tags.
    const val CONTROL_HELLO = 1
    const val CONTROL_PING = 2
    const val CONTROL_PONG = 3
    const val CONTROL_TALK_STATE = 4
    const val CONTROL_MUTE_STATE = 5
    const val CONTROL_PEER_JOINED = 6
    const val CONTROL_PEER_LEFT = 7
    const val CONTROL_BYE = 8
}

data class DecodedAudio(
    val senderId: String,
    val sequence: Int,
    val timestampMs: Int,
    val flags: Int,
    val sampleCount: Int,
)

/** Parsed UDP beacon. */
data class BeaconInfo(
    val nodeId: String,
    val displayName: String,
    val controlPort: Int,
    val audioPort: Int,
    val isRelay: Boolean,
)

sealed interface ControlMessage {
    /** Join handshake: identifies the node on the control channel. */
    data class Hello(
        val nodeId: String,
        val name: String,
        val audioPort: Int,
        val isRelay: Boolean,
    ) : ControlMessage
    data object Ping : ControlMessage
    data object Pong : ControlMessage
    data class TalkState(val talking: Boolean) : ControlMessage
    data class MuteState(val muted: Boolean) : ControlMessage
    /** Relay host informs clients about another rider's presence. */
    data class PeerJoined(val peerId: String, val name: String, val isRelay: Boolean) : ControlMessage
    data class PeerLeft(val peerId: String) : ControlMessage
    data object Bye : ControlMessage
}

/** Stateless codec helpers. Everything here is pure Kotlin and unit-testable on the JVM. */
object WireCodec {

    // ------------------------------------------------------------------ audio

    fun encodeAudio(
        senderId: String,
        sequence: Int,
        timestampMs: Int,
        flags: Int,
        samples: ShortArray,
        count: Int,
    ): ByteArray = encodeAudio(parseUuid(senderId), sequence, timestampMs, flags, samples, count)

    fun encodeAudio(
        senderUuid: UUID,
        sequence: Int,
        timestampMs: Int,
        flags: Int,
        samples: ShortArray,
        count: Int,
    ): ByteArray {
        require(count in 1..Wire.MAX_SAMPLES_PER_PACKET) { "Invalid sample count: $count" }
        require(count <= samples.size) { "Sample buffer too small" }
        val payloadBytes = count * 2
        val buffer = ByteBuffer.allocate(Wire.AUDIO_HEADER_BYTES + payloadBytes)
        buffer.put(Wire.AUDIO_MAGIC_0.toByte())
        buffer.put(Wire.AUDIO_MAGIC_1.toByte())
        buffer.put(Wire.VERSION.toByte())
        buffer.put(flags.toByte())
        buffer.putLong(senderUuid.mostSignificantBits)
        buffer.putLong(senderUuid.leastSignificantBits)
        buffer.putInt(sequence)
        buffer.putInt(timestampMs)
        buffer.putShort(payloadBytes.toShort())
        for (i in 0 until count) buffer.putShort(samples[i])
        return buffer.array()
    }

    /**
     * Parses a datagram and copies PCM samples into [out]. Returns null for
     * anything malformed so corrupt UDP packets can never reach the mixer.
     */
    fun decodeAudio(bytes: ByteArray, length: Int, out: ShortArray): DecodedAudio? {
        if (length < Wire.AUDIO_HEADER_BYTES || length > bytes.size) return null
        if (bytes[0] != Wire.AUDIO_MAGIC_0.toByte() || bytes[1] != Wire.AUDIO_MAGIC_1.toByte()) return null
        if (bytes[2].toInt() and 0xFF != Wire.VERSION) return null
        val flags = bytes[3].toInt() and 0xFF
        val buffer = ByteBuffer.wrap(bytes, 0, length)
        val msb = buffer.getLong(4)
        val lsb = buffer.getLong(12)
        val sequence = buffer.getInt(20)
        val timestamp = buffer.getInt(24)
        val payloadBytes = buffer.getShort(28).toInt() and 0xFFFF
        if (payloadBytes == 0 || payloadBytes % 2 != 0) return null
        if (payloadBytes > Wire.MAX_AUDIO_PAYLOAD_BYTES) return null
        if (Wire.AUDIO_HEADER_BYTES + payloadBytes > length) return null
        val sampleCount = payloadBytes / 2
        if (sampleCount > out.size) return null
        var offset = Wire.AUDIO_HEADER_BYTES
        for (i in 0 until sampleCount) {
            out[i] = ((bytes[offset].toInt() shl 8) or (bytes[offset + 1].toInt() and 0xFF)).toShort()
            offset += 2
        }
        return DecodedAudio(
            senderId = UUID(msb, lsb).toString(),
            sequence = sequence,
            timestampMs = timestamp,
            flags = flags,
            sampleCount = sampleCount,
        )
    }

    // ----------------------------------------------------------------- beacon

    fun encodeBeacon(info: BeaconInfo): ByteArray {
        val nameBytes = truncateUtf8(info.displayName, Wire.MAX_NAME_BYTES)
        val uuid = parseUuid(info.nodeId)
        val buffer = ByteBuffer.allocate(29 + nameBytes.size)
        buffer.put(Wire.BEACON_MAGIC_0.toByte())
        buffer.put(Wire.BEACON_MAGIC_1.toByte())
        buffer.put(Wire.VERSION.toByte())
        buffer.put((if (info.isRelay) Wire.FLAG_RELAY_NODE else 0).toByte())
        buffer.putLong(uuid.mostSignificantBits)
        buffer.putLong(uuid.leastSignificantBits)
        buffer.putInt(info.controlPort)
        buffer.putInt(info.audioPort)
        buffer.put(nameBytes.size.toByte())
        buffer.put(nameBytes)
        return buffer.array()
    }

    fun decodeBeacon(bytes: ByteArray, length: Int): BeaconInfo? {
        if (length < 29 || length > bytes.size) return null
        if (bytes[0] != Wire.BEACON_MAGIC_0.toByte() || bytes[1] != Wire.BEACON_MAGIC_1.toByte()) return null
        if (bytes[2].toInt() and 0xFF != Wire.VERSION) return null
        val flags = bytes[3].toInt() and 0xFF
        val buffer = ByteBuffer.wrap(bytes, 0, length)
        val msb = buffer.getLong(4)
        val lsb = buffer.getLong(12)
        val controlPort = buffer.getInt(20)
        val audioPort = buffer.getInt(24)
        val nameLength = bytes[28].toInt() and 0xFF
        if (nameLength > Wire.MAX_NAME_BYTES) return null
        if (29 + nameLength > length) return null
        if (controlPort !in 1..65535 || audioPort !in 1..65535) return null
        val name = String(bytes, 29, nameLength, Charsets.UTF_8)
        return BeaconInfo(
            nodeId = UUID(msb, lsb).toString(),
            displayName = name,
            controlPort = controlPort,
            audioPort = audioPort,
            isRelay = flags and Wire.FLAG_RELAY_NODE != 0,
        )
    }

    // ---------------------------------------------------------------- control

    fun encodeControl(message: ControlMessage): ByteArray {
        val buffer = when (message) {
            is ControlMessage.Hello -> {
                val uuid = parseUuid(message.nodeId)
                val name = truncateUtf8(message.name, Wire.MAX_NAME_BYTES)
                ByteBuffer.allocate(21 + name.size).apply {
                    put(Wire.CONTROL_HELLO.toByte())
                    putLong(uuid.mostSignificantBits)
                    putLong(uuid.leastSignificantBits)
                    put(name.size.toByte())
                    put(name)
                    putShort(message.audioPort.coerceIn(1, 65535).toShort())
                    put((if (message.isRelay) Wire.FLAG_RELAY_NODE else 0).toByte())
                }
            }

            ControlMessage.Ping -> ByteBuffer.allocate(1).put(Wire.CONTROL_PING.toByte())
            ControlMessage.Pong -> ByteBuffer.allocate(1).put(Wire.CONTROL_PONG.toByte())
            is ControlMessage.TalkState ->
                ByteBuffer.allocate(2).put(Wire.CONTROL_TALK_STATE.toByte()).put((if (message.talking) 1 else 0).toByte())

            is ControlMessage.MuteState ->
                ByteBuffer.allocate(2).put(Wire.CONTROL_MUTE_STATE.toByte()).put((if (message.muted) 1 else 0).toByte())

            is ControlMessage.PeerJoined -> {
                val uuid = parseUuid(message.peerId)
                val name = truncateUtf8(message.name, Wire.MAX_NAME_BYTES)
                // [type:1][uuid:16][nameLen:1][name:nameLen][flags:1]
                ByteBuffer.allocate(19 + name.size).apply {
                    put(Wire.CONTROL_PEER_JOINED.toByte())
                    putLong(uuid.mostSignificantBits)
                    putLong(uuid.leastSignificantBits)
                    put(name.size.toByte())
                    put(name)
                    put((if (message.isRelay) Wire.FLAG_RELAY_NODE else 0).toByte())
                }
            }

            is ControlMessage.PeerLeft -> {
                val uuid = parseUuid(message.peerId)
                ByteBuffer.allocate(17).apply {
                    put(Wire.CONTROL_PEER_LEFT.toByte())
                    putLong(uuid.mostSignificantBits)
                    putLong(uuid.leastSignificantBits)
                }
            }

            ControlMessage.Bye -> ByteBuffer.allocate(1).put(Wire.CONTROL_BYE.toByte())
        }
        return buffer.array()
    }

    fun decodeControl(bytes: ByteArray, length: Int = bytes.size): ControlMessage? {
        if (length < 1 || length > bytes.size) return null
        return try {
            when (bytes[0].toInt() and 0xFF) {
                Wire.CONTROL_HELLO -> {
                    if (length < 21) return null
                    val nodeId = readUuid(bytes, 1)
                    val nameLength = bytes[17].toInt() and 0xFF
                    if (nameLength > Wire.MAX_NAME_BYTES || 18 + nameLength + 3 != length) return null
                    val name = String(bytes, 18, nameLength, Charsets.UTF_8)
                    val portOffset = 18 + nameLength
                    val audioPort = ((bytes[portOffset].toInt() and 0xFF) shl 8) or
                        (bytes[portOffset + 1].toInt() and 0xFF)
                    val relay = (bytes[portOffset + 2].toInt() and Wire.FLAG_RELAY_NODE) != 0
                    ControlMessage.Hello(nodeId, name, audioPort, relay)
                }

                Wire.CONTROL_PING -> if (length == 1) ControlMessage.Ping else null
                Wire.CONTROL_PONG -> if (length == 1) ControlMessage.Pong else null
                Wire.CONTROL_TALK_STATE -> if (length == 2) ControlMessage.TalkState(bytes[1].toInt() != 0) else null
                Wire.CONTROL_MUTE_STATE -> if (length == 2) ControlMessage.MuteState(bytes[1].toInt() != 0) else null
                Wire.CONTROL_PEER_JOINED -> {
                    // [type:1][uuid:16][nameLen:1][name:nameLen][flags:1]
                    if (length < 19) return null
                    val nameLength = bytes[17].toInt() and 0xFF
                    if (nameLength > Wire.MAX_NAME_BYTES || 18 + nameLength + 1 != length) return null
                    val peerId = readUuid(bytes, 1)
                    val name = String(bytes, 18, nameLength, Charsets.UTF_8)
                    val relay = (bytes[18 + nameLength].toInt() and Wire.FLAG_RELAY_NODE) != 0
                    ControlMessage.PeerJoined(peerId, name, relay)
                }

                Wire.CONTROL_PEER_LEFT -> if (length == 17) ControlMessage.PeerLeft(readUuid(bytes, 1)) else null
                Wire.CONTROL_BYE -> if (length == 1) ControlMessage.Bye else null
                else -> null
            }
        } catch (_: RuntimeException) {
            null
        }
    }

    // -------------------------------------------------- TCP control framing

    /** Frames a control message with a 4-byte length prefix for TCP streams. */
    fun frameTcp(message: ControlMessage): ByteArray = frameTcpPayload(encodeControl(message))

    fun frameTcpPayload(payload: ByteArray): ByteArray {
        val out = ByteArray(4 + payload.size)
        ByteBuffer.wrap(out).putInt(payload.size).put(payload)
        return out
    }

    /** Reads one length-prefixed control frame. Throws EOFException at stream end. */
    @Throws(IOException::class)
    fun readTcpFrame(input: DataInputStream): ByteArray {
        val length = input.readInt()
        if (length !in 1..Wire.MAX_CONTROL_FRAME_BYTES) {
            throw IOException("Invalid control frame length: $length")
        }
        val payload = ByteArray(length)
        input.readFully(payload)
        return payload
    }

    @Throws(IOException::class)
    fun writeTcpFrame(output: OutputStream, payload: ByteArray) {
        val frame = frameTcpPayload(payload)
        output.write(frame)
        output.flush()
    }

    // --------------------------------------------- Bluetooth RFCOMM framing

    /** RFCOMM frame: [kind:1][length:2][payload]. */
    fun frameRfcomm(kind: Int, payload: ByteArray, offset: Int = 0, length: Int = payload.size - offset): ByteArray {
        require(length in 1..0xFFFF) { "Invalid RFCOMM payload length: $length" }
        val out = ByteArray(3 + length)
        out[0] = kind.toByte()
        out[1] = ((length ushr 8) and 0xFF).toByte()
        out[2] = (length and 0xFF).toByte()
        System.arraycopy(payload, offset, out, 3, length)
        return out
    }

    /** Reads one RFCOMM frame into a fresh array: [kind in low byte, payload bytes]. */
    @Throws(IOException::class)
    fun readRfcommFrame(input: DataInputStream): Pair<Int, ByteArray> {
        val kind = input.read()
        if (kind < 0) throw EOFException("RFCOMM stream closed")
        val hi = input.read()
        val lo = input.read()
        if (hi < 0 || lo < 0) throw EOFException("Truncated RFCOMM header")
        val length = (hi shl 8) or lo
        if (length !in 1..Wire.MAX_CONTROL_FRAME_BYTES) throw IOException("Invalid RFCOMM length: $length")
        val payload = ByteArray(length)
        input.readFully(payload)
        return kind to payload
    }

    // ---------------------------------------------------------------- helpers

    fun parseUuid(text: String): UUID = try {
        UUID.fromString(text)
    } catch (_: IllegalArgumentException) {
        // Deterministic fallback keeps the protocol running even for odd stored IDs.
        UUID.nameUUIDFromBytes(text.toByteArray(Charsets.UTF_8))
    }

    /** Encodes up to [maxBytes] of UTF-8 without ever splitting a code point. */
    fun truncateUtf8(text: String, maxBytes: Int): ByteArray {
        if (maxBytes <= 0) return ByteArray(0)
        val full = text.toByteArray(Charsets.UTF_8)
        if (full.size <= maxBytes) return full
        val out = ByteArray(maxBytes)
        var byteLength = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            val charCount = Character.charCount(codePoint)
            val encoded = text.substring(index, index + charCount).toByteArray(Charsets.UTF_8)
            if (byteLength + encoded.size > maxBytes) break
            System.arraycopy(encoded, 0, out, byteLength, encoded.size)
            byteLength += encoded.size
            index += charCount
        }
        return if (byteLength == maxBytes) out else out.copyOf(byteLength)
    }

    private fun readUuid(bytes: ByteArray, offset: Int): String {
        val buffer = ByteBuffer.wrap(bytes, offset, 16)
        return UUID(buffer.long, buffer.long).toString()
    }
}
