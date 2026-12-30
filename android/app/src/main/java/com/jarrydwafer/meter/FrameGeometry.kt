package com.jarrydwafer.meter

import kotlin.math.floor

/** A rectangle in normalised frame coordinates (0 to 1, origin top left). */
data class NormRect(val x: Double, val y: Double, val w: Double, val h: Double)

/** Clockwise quarter turns that bring a back camera's sensor image upright on screen. */
fun quarterTurns(sensorOrientation: Int, displayRotationDegrees: Int): Int =
    ((sensorOrientation - displayRotationDegrees + 360) % 360) / 90

/** Calls [block] with a sensor position turned clockwise into the upright frame. */
inline fun <R> withUpright(x: Double, y: Double, turns: Int, block: (Double, Double) -> R): R =
    when (turns and 3) {
        1 -> block(1 - y, x)
        2 -> block(1 - x, 1 - y)
        3 -> block(y, 1 - x)
        else -> block(x, y)
    }

fun sensorToUpright(x: Double, y: Double, turns: Int): Pair<Double, Double> =
    withUpright(x, y, turns) { ux, uy -> Pair(ux, uy) }

private fun turnClockwise(r: NormRect, turns: Int): NormRect {
    var out = r
    repeat(turns and 3) { out = NormRect(1 - out.y - out.h, out.x, out.h, out.w) }
    return out
}

fun uprightToSensor(rect: NormRect, turns: Int): NormRect = turnClockwise(rect, 4 - (turns and 3))

fun sensorToUprightRect(rect: NormRect, turns: Int): NormRect = turnClockwise(rect, turns)

/** Which of the nine metering cells an upright position falls in, row by row. */
fun cellIndex(uprightX: Double, uprightY: Double, crop: NormRect): Int {
    val col = floor((uprightX - crop.x) / crop.w * 3).toInt().coerceIn(0, 2)
    val row = floor((uprightY - crop.y) / crop.h * 3).toInt().coerceIn(0, 2)
    return row * 3 + col
}

/** Offsets that add up to a source index: `column[col] + row[row]`. Far faster than mapping each pixel. */
class PreviewTables(val column: IntArray, val row: IntArray)

/**
 * Maps a [w] x [h] upright preview of [crop] onto an image buffer. After a quarter turn each
 * sensor axis depends on just one preview axis, so one offset per column and per row is enough.
 */
fun previewTables(
    w: Int,
    h: Int,
    crop: NormRect,
    turns: Int,
    imageWidth: Int,
    imageHeight: Int,
    rowStride: Int,
    pixelStride: Int,
): PreviewTables {
    val back = 4 - (turns and 3)
    fun index(sx: Double, sy: Double, useX: Boolean, useY: Boolean): Int {
        val px = (sx * imageWidth).toInt().coerceIn(0, imageWidth - 1)
        val py = (sy * imageHeight).toInt().coerceIn(0, imageHeight - 1)
        return (if (useY) py * rowStride else 0) + (if (useX) px * pixelStride else 0)
    }
    val swapped = turns and 1 == 1
    val midX = crop.x + crop.w / 2
    val midY = crop.y + crop.h / 2
    val column = IntArray(w) { col ->
        val ux = crop.x + crop.w * (col + 0.5) / w
        withUpright(ux, midY, back) { sx, sy -> index(sx, sy, !swapped, swapped) }
    }
    val row = IntArray(h) { r ->
        val uy = crop.y + crop.h * (r + 0.5) / h
        withUpright(midX, uy, back) { sx, sy -> index(sx, sy, swapped, !swapped) }
    }
    return PreviewTables(column, row)
}
