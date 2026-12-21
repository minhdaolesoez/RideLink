package com.ridelink.intercom.transport

import com.ridelink.intercom.audio.AudioSpec

/**
 * Fixed-capacity adaptive jitter buffer for one remote talker.
 *
 * Sequence numbers count transmitted 20 ms frames. The first frame of a talk
 * spurt carries [Wire.FLAG_START_OF_SPURT] and resets playout: the buffer
 * primes for `targetDepthFrames - 1` pull slots so slight network jitter does
 * not cause an immediate underrun.
 *
 * Behaviour:
 *  - Out-of-order packets are inserted by sequence number (no reordering loss).
 *  - Duplicates and packets older than the playout cursor are dropped.
 *  - A small gap (1..RESYNC_GAP frames) triggers one-frame concealment (the
 *    last frame faded by 6 dB, then silence) while the cursor waits for the
 *    next packet. A larger jump resynchronises to the newest buffered frame.
 *  - Each underrun burst raises the target depth by one frame (AIMD-style);
 *    100 consecutive good frames lower it by one, bounded by min/max depth.
 *  - After empty for SPURT_END_MISSES frames the buffer goes idle again.
 *
 * The buffer never allocates on push/pull. All public methods are thread-safe;
 * push() is called from the network thread and pull() from the audio thread.
 */
class JitterBuffer(
    private val frameSamples: Int = AudioSpec.FRAME_SAMPLES,
    val minDepthFrames: Int = 1,
    val maxDepthFrames: Int = 4,
    initialDepthFrames: Int = 2,
    /** Empty pulls before the talk spurt is declared finished (default 4 = 80 ms). */
    private val spurtEndMisses: Int = SPURT_END_MISSES,
    /** Consecutive played frames required before lowering target depth. */
    private val goodFramesToReduce: Int = GOOD_FRAMES_TO_REDUCE_DEPTH,
    /**
     * When > 0, the first concealment frame fades the last frame linearly to
     * silence over this many milliseconds (2–5 ms in Pillion mode) instead of
     * replaying it at a fixed -6 dB. Keeps the legacy stepped fade when 0.
     */
    private val edgeFadeMs: Float = 0f,
) {
    enum class PullResult { IDLE, PRIME, PLAYED, CONCEALED }

    private val fadeSamples: Int = (edgeFadeMs / 1000f * AudioSpec.SAMPLE_RATE)
        .toInt()
        .coerceIn(0, frameSamples)

    private val capacity = 64
    private val frames = Array(capacity) { ShortArray(frameSamples) }
    private val seqs = IntArray(capacity)
    private val lastFrame = ShortArray(frameSamples)

    private var head = 0
    private var size = 0

    private var playing = false
    private var nextSeq = 0
    private var prefillRemaining = 0
    private var missingStreak = 0
    private var goodFrameCount = 0
    private var lastPlayedSeq = 0
    private var hasPlayed = false

    @Volatile
    var targetDepthFrames: Int = initialDepthFrames.coerceIn(minDepthFrames, maxDepthFrames)
        private set

    @Volatile
    var framesPlayed: Long = 0
        private set

    @Volatile
    var framesConcealed: Long = 0
        private set

    @Volatile
    var packetsDropped: Long = 0
        private set

    @Volatile
    var underrunEvents: Long = 0
        private set

    val isPlaying: Boolean
        @Synchronized get() = playing

    val bufferedFrames: Int
        @Synchronized get() = size

    /** Target playout delay contributed by this buffer, in milliseconds. */
    val targetDelayMs: Int
        get() = targetDepthFrames * (frameSamples * 1000 / AudioSpec.SAMPLE_RATE)

    @Synchronized
    fun reset() {
        head = 0
        size = 0
        playing = false
        nextSeq = 0
        prefillRemaining = 0
        missingStreak = 0
        goodFrameCount = 0
        lastPlayedSeq = 0
        hasPlayed = false
        targetDepthFrames = (targetDepthFrames).coerceIn(minDepthFrames, maxDepthFrames)
        lastFrame.fill(0)
    }

    /**
     * Inserts one decoded frame.
     *
     * @return true when the frame was buffered, false when it was a duplicate,
     *         stale, or outside the reorder window.
     */
    @Synchronized
    fun push(
        sequence: Int,
        samples: ShortArray,
        offset: Int = 0,
        flags: Int = 0,
    ): Boolean {
        if (samples.size - offset < frameSamples) return false
        val isStart = flags and Wire.FLAG_START_OF_SPURT != 0

        if (isStart) {
            if (playing) {
                val diff = sequence - nextSeq
                if (diff < 0) return false
                if (diff == 0 && containsSequence(sequence)) return false
            }
            beginSpurt(sequence)
        } else if (!playing) {
            // Never accept a random late packet as a new talk spurt; only recover
            // when we have no history or the sequence is clearly past the tail.
            if (hasPlayed && (sequence - lastPlayedSeq) in 1..STALE_TAIL_FRAMES) {
                packetsDropped++
                return false
            }
            beginSpurt(sequence)
        }

        if (containsSequence(sequence)) {
            packetsDropped++
            return false
        }

        // Late relative to the playout cursor.
        val relative = sequence - nextSeq
        if (relative < 0) {
            packetsDropped++
            return false
        }
        // Too far ahead to fit in the reorder window.
        if (size > 0) {
            val newestDiff = sequence - seqAt(size - 1)
            if (newestDiff > 0 && relative >= capacity) {
                packetsDropped++
                return false
            }
        } else if (relative >= capacity) {
            packetsDropped++
            return false
        }

        // Find insertion index keeping the queue sorted by sequence.
        var insertAt = size
        for (i in 0 until size) {
            if (sequence - seqAt(i) < 0) {
                insertAt = i
                break
            }
        }
        if (insertAt >= capacity) {
            packetsDropped++
            return false
        }
        if (size == capacity) {
            // Drop the newest frame to make room for a more urgent older one.
            if (insertAt >= capacity) {
                packetsDropped++
                return false
            }
            size--
        }
        // Shift slots right from the back to the insertion point.
        var i = size
        while (i > insertAt) {
            val dst = (head + i) % capacity
            val src = (head + i - 1) % capacity
            System.arraycopy(frames[src], 0, frames[dst], 0, frameSamples)
            seqs[dst] = seqs[src]
            i--
        }
        val slot = (head + insertAt) % capacity
        System.arraycopy(samples, offset, frames[slot], 0, frameSamples)
        seqs[slot] = sequence
        size++
        return true
    }

    /**
     * Pulls the next playout frame into [out] at [offset].
     * Always writes exactly [frameSamples] samples.
     */
    @Synchronized
    fun pull(out: ShortArray, offset: Int = 0): PullResult {
        require(out.size - offset >= frameSamples) { "Output buffer too small" }

        if (!playing) {
            fillSilence(out, offset)
            return PullResult.IDLE
        }

        if (prefillRemaining > 0) {
            prefillRemaining--
            fillSilence(out, offset)
            return PullResult.PRIME
        }

        // Discard any frames that fell behind the cursor.
        while (size > 0 && (seqAt(0) - nextSeq) < 0) {
            popHead()
            packetsDropped++
        }

        if (size > 0 && seqAt(0) == nextSeq) {
            val playedSeq = seqAt(0)
            System.arraycopy(frames[head], 0, out, offset, frameSamples)
            System.arraycopy(frames[head], 0, lastFrame, 0, frameSamples)
            popHead()
            nextSeq = playedSeq + 1
            lastPlayedSeq = playedSeq
            hasPlayed = true
            missingStreak = 0
            framesPlayed++
            goodFrameCount++
            if (goodFrameCount >= goodFramesToReduce && targetDepthFrames > minDepthFrames) {
                targetDepthFrames--
                goodFrameCount = 0
            }
            return PullResult.PLAYED
        }

        if (size > 0) {
            // Frames are buffered but the next expected one has not arrived.
            val gap = seqAt(0) - nextSeq
            if (gap > RESYNC_GAP_FRAMES) {
                // Too large a jump: jump the cursor and play the next buffered frame now.
                nextSeq = seqAt(0)
                missingStreak = 0
                return pull(out, offset)
            }
            val firstMiss = missingStreak == 0
            if (firstMiss) onUnderrunBurst()
            writeConcealment(out, offset, fade = firstMiss)
            nextSeq++
            missingStreak++
            if (missingStreak > MAX_GAP_CONCEAL) {
                nextSeq = seqAt(0)
                missingStreak = 0
            }
            return PullResult.CONCEALED
        }

        // Buffer empty: wait a few frames for in-flight packets, then stop.
        val firstMiss = missingStreak == 0
        if (firstMiss) onUnderrunBurst()
        missingStreak++
        if (missingStreak > spurtEndMisses) {
            finishSpurt()
            fillSilence(out, offset)
            return PullResult.IDLE
        }
        writeConcealment(out, offset, fade = firstMiss)
        nextSeq++
        return PullResult.CONCEALED
    }

    // --------------------------------------------------------------- internals

    private fun beginSpurt(sequence: Int) {
        head = 0
        size = 0
        playing = true
        nextSeq = sequence
        prefillRemaining = (targetDepthFrames - 1).coerceAtLeast(0)
        missingStreak = 0
        goodFrameCount = 0
        lastFrame.fill(0)
    }

    private fun finishSpurt() {
        playing = false
        head = 0
        size = 0
        prefillRemaining = 0
        missingStreak = 0
        // lastPlayedSeq stays on the frame that actually played, so late tail
        // packets that arrive after the 100 ms drain window are still recognised.
        lastFrame.fill(0)
    }

    private fun onUnderrunBurst() {
        underrunEvents++
        // Raise the target depth so the next talk spurt starts with more cushion.
        if (targetDepthFrames < maxDepthFrames) targetDepthFrames++
    }

    private fun writeConcealment(out: ShortArray, offset: Int, fade: Boolean) {
        framesConcealed++
        if (!fade) {
            fillSilence(out, offset)
            return
        }
        if (fadeSamples > 0) {
            // Pillion fast path: linear edge fade over 2–5 ms removes the click
            // at the end of a talk spurt / underrun without replaying a full echo.
            for (i in 0 until frameSamples) {
                if (i < fadeSamples) {
                    val gain = 1f - i.toFloat() / fadeSamples
                    out[offset + i] = (lastFrame[i] * gain).toInt().toShort()
                } else {
                    out[offset + i] = 0
                }
            }
        } else {
            // Legacy: replay the last frame 6 dB down as a soft fade.
            for (i in 0 until frameSamples) {
                out[offset + i] = (lastFrame[i] * 0.5f).toInt().toShort()
            }
        }
    }

    private fun popHead() {
        if (size <= 0) return
        head = (head + 1) % capacity
        size--
        if (size == 0) head = 0
    }

    private fun containsSequence(sequence: Int): Boolean {
        for (i in 0 until size) {
            if (seqAt(i) == sequence) return true
        }
        return false
    }

    private fun seqAt(index: Int): Int = seqs[(head + index) % capacity]

    private fun fillSilence(out: ShortArray, offset: Int) {
        out.fill(0, offset, offset + frameSamples)
    }

    companion object {
        /** A jump larger than this many frames skips ahead instead of concealing. */
        private const val RESYNC_GAP_FRAMES = 4
        /** Maximum consecutive concealed frames while waiting for a buffered gap to close. */
        private const val MAX_GAP_CONCEAL = 5
        /** Empty pulls before the talk spurt is declared finished (legacy default). */
        private const val SPURT_END_MISSES = 4
        /** Non-START packets this close to the last played frame are stale spurt tail. */
        private const val STALE_TAIL_FRAMES = 6
        /** Consecutive played frames required before lowering target depth (legacy default). */
        private const val GOOD_FRAMES_TO_REDUCE_DEPTH = 100

        /**
         * Pillion 1-to-1 fast path: start at a single 20 ms frame (prefill 0),
         * expand smoothly to at most 40 ms only on an underrun spike, return to
         * 20 ms after 40 good frames (0.8 s), end spurts after 60 ms of silence
         * and fade the last 4 ms on underrun recovery.
         */
        fun pillion(): JitterBuffer = JitterBuffer(
            minDepthFrames = 1,
            maxDepthFrames = 2,
            initialDepthFrames = 1,
            spurtEndMisses = 3,
            goodFramesToReduce = 40,
            edgeFadeMs = 4f,
        )
    }
}
