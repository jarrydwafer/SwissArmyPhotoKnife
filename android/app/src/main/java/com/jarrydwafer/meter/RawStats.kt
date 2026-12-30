package com.jarrydwafer.meter

import java.nio.ShortBuffer
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class Cfa { RGGB, GRBG, GBRG, BGGR }

/** [y] is linear brightness from 0 up, where 1 is sensor white. [clip] is the clipped share. */
data class CellStat(val y: Double, val clip: Double, val groups: Int)

data class RawResult(val y: Double, val clip: Double, val cells: List<CellStat>)

private const val CLIP_LEVEL = 0.98

/**
 * Measures linear brightness over [crop] (sensor coordinates) from a RAW Bayer frame.
 *
 * Works on aligned 2 x 2 Bayer groups. Brightness is the mean of the two green sites. Noise
 * below black is kept in the sum, so that dark areas average correctly, and only the final
 * means are held at zero. The nine cells follow the upright screen layout.
 */
fun measureRaw(
    samples: ShortBuffer,
    width: Int,
    height: Int,
    rowStridePixels: Int,
    cfa: Cfa,
    black: Double,
    white: Double,
    crop: NormRect,
    quarterTurns: Int,
    maxGroups: Int = 100_000,
    gain: (Double, Double) -> Double = { _, _ -> 1.0 },
): RawResult {
    val x0 = (floor(crop.x * width).toInt().coerceIn(0, width - 2)) and 1.inv()
    val y0 = (floor(crop.y * height).toInt().coerceIn(0, height - 2)) and 1.inv()
    val x1 = min(width, max(x0 + 2, ceil((crop.x + crop.w) * width).toInt()))
    val y1 = min(height, max(y0 + 2, ceil((crop.y + crop.h) * height).toInt()))
    val columns = (x1 - x0) / 2
    val rows = (y1 - y0) / 2

    var step = max(1, ceil(sqrt(columns.toDouble() * rows / maxGroups)).toInt())
    while (ceil(columns.toDouble() / step) * ceil(rows.toDouble() / step) > maxGroups) step++

    // Green sits on the main diagonal of the group for GRBG and GBRG, else on the other one.
    val greenOnMain = cfa == Cfa.GRBG || cfa == Cfa.GBRG
    val clipAt = CLIP_LEVEL * white
    val range = white - black
    val uprightCrop = sensorToUprightRect(crop, quarterTurns)

    val sum = DoubleArray(9)
    val clipped = IntArray(9)
    val groups = IntArray(9)

    var y = y0
    while (y + 1 < y1) {
        val row = y * rowStridePixels
        val next = row + rowStridePixels
        var x = x0
        while (x + 1 < x1) {
            val a = samples.get(row + x).toInt() and 0xFFFF
            val b = samples.get(row + x + 1).toInt() and 0xFFFF
            val c = samples.get(next + x).toInt() and 0xFFFF
            val d = samples.get(next + x + 1).toInt() and 0xFFFF
            val green = if (greenOnMain) a + d else b + c
            val nx = (x + 1.0) / width
            val ny = (y + 1.0) / height
            val value = (green / 2.0 - black) / range / gain(nx, ny)
            val cell = withUpright(nx, ny, quarterTurns) { ux, uy -> cellIndex(ux, uy, uprightCrop) }
            sum[cell] += value
            groups[cell]++
            if (a >= clipAt || b >= clipAt || c >= clipAt || d >= clipAt) clipped[cell]++
            x += 2 * step
        }
        y += 2 * step
    }

    val cells = List(9) { i ->
        val n = groups[i]
        if (n == 0) CellStat(0.0, 0.0, 0)
        else CellStat(max(0.0, sum[i] / n), clipped[i].toDouble() / n, n)
    }
    val total = max(1, groups.sum())
    return RawResult(max(0.0, sum.sum() / total), clipped.sum().toDouble() / total, cells)
}

/** Raw sample statistics for the four Bayer positions (row by row), for black level checks. */
data class SiteLevels(val mean: DoubleArray, val sd: DoubleArray, val zeroShare: Double)

/** Reads a central square of [size] pixels, without black subtraction or scaling. */
fun siteLevels(samples: ShortBuffer, width: Int, height: Int, rowStridePixels: Int, size: Int = 400): SiteLevels {
    val x0 = ((width - size) / 2) and 1.inv()
    val y0 = ((height - size) / 2) and 1.inv()
    val sum = DoubleArray(4)
    val squares = DoubleArray(4)
    val count = IntArray(4)
    var zeros = 0
    for (y in y0 until y0 + size) {
        for (x in x0 until x0 + size) {
            val v = (samples.get(y * rowStridePixels + x).toInt() and 0xFFFF).toDouble()
            val site = ((y - y0) and 1) * 2 + ((x - x0) and 1)
            sum[site] += v
            squares[site] += v * v
            count[site]++
            if (v == 0.0) zeros++
        }
    }
    val mean = DoubleArray(4) { sum[it] / count[it] }
    val sd = DoubleArray(4) { sqrt(max(0.0, squares[it] / count[it] - mean[it] * mean[it])) }
    return SiteLevels(mean, sd, zeros.toDouble() / count.sum())
}
