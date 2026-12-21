package com.ridelink.intercom.audio.dsp

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

internal const val DspLn10: Double = 2.302585092994046

/** Linear amplitude -> dB, clamped at [floorDb] for silence. */
internal fun linearToDb(value: Float, floorDb: Float = -120f): Float {
    if (!value.isFinite() || value <= 1e-9f) return floorDb
    val db = (20.0 * ln(value.toDouble()) / DspLn10).toFloat()
    return if (db.isFinite()) db.coerceIn(floorDb, 20f) else floorDb
}

/** One-pole smoothing coefficient for a time constant in milliseconds. */
internal fun timeCoefficient(timeMs: Float, sampleRate: Float): Double {
    val samples = (timeMs.coerceAtLeast(0.01f) / 1000f * sampleRate).coerceAtLeast(0.01f).toDouble()
    return 1.0 - exp(-1.0 / samples)
}

internal fun dbToLinearDouble(db: Float): Double = 10.0.pow(db.toDouble() / 20.0)
