package com.ridelink.intercom.ui

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Formats a dBFS value for compact meter labels. */
fun formatDb(value: Float): String =
    if (value <= -119f) "-∞ dB" else String.format(Locale.US, "%.1f dB", value)

/** Formats a negative gain-reduction value; tiny reductions read as 0 dB. */
fun formatReduction(value: Float): String =
    if (value > -0.05f) "0.0 dB" else String.format(Locale.US, "%.1f dB", value)

/** Formats a signed gain/level change, e.g. "+2.4 dB" or "-8.0 dB". */
fun formatSignedDb(value: Float): String =
    if (abs(value) < 0.05f) "0.0 dB" else String.format(Locale.US, "%+.1f dB", value)

/** Compact RNNoise VAD probability with two decimals. */
fun formatVad(value: Float): String = String.format(Locale.US, "%.2f", value.coerceIn(0f, 1f))

/** Maps dBFS onto 0..1 for a meter whose floor is [floorDb] and ceiling is 0 dBFS. */
fun meterFraction(db: Float, floorDb: Float = -60f): Float =
    ((db - floorDb) / (0f - floorDb)).coerceIn(0f, 1f)

fun formatPercent(volume: Float): String = "${(volume * 100f).roundToInt()}%"

fun formatSignedHz(value: Float): String = "${value.roundToInt()} Hz"
