package com.jarrydwafer.meter

import java.nio.ShortBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RawStatsTest {

    private val full = NormRect(0.0, 0.0, 1.0, 1.0)

    private fun frame(w: Int, h: Int, value: (Int, Int) -> Int): ShortBuffer {
        val a = ShortArray(w * h)
        for (y in 0 until h) for (x in 0 until w) a[y * w + x] = value(x, y).toShort()
        return ShortBuffer.wrap(a)
    }

    private fun isGreen(cfa: Cfa, x: Int, y: Int): Boolean {
        val sameParity = (x % 2) == (y % 2)
        return if (cfa == Cfa.GRBG || cfa == Cfa.GBRG) sameParity else !sameParity
    }

    private fun measure(
        data: ShortBuffer,
        w: Int = 60,
        h: Int = 60,
        cfa: Cfa = Cfa.GBRG,
        black: Double = 0.0,
        white: Double = 1000.0,
        crop: NormRect = full,
        turns: Int = 0,
        gain: (Double, Double) -> Double = { _, _ -> 1.0 },
    ) = measureRaw(data, w, h, w, cfa, black, white, crop, turns, gain = gain)

    @Test fun uniformGreyGivesNormalisedGreen() {
        val r = measure(frame(60, 60) { _, _ -> 511 }, white = 1022.0)
        assertEquals(0.5, r.y, 1e-9)
        assertEquals(0.0, r.clip, 1e-9)
    }

    @Test fun onlyGreenSitesCountForEachCfa() {
        for (cfa in Cfa.values()) {
            val data = frame(60, 60) { x, y -> if (isGreen(cfa, x, y)) 100 else 900 }
            assertEquals(cfa.name, 0.1, measure(data, cfa = cfa).y, 1e-9)
        }
    }

    @Test fun blackIsSubtracted() {
        val r = measure(frame(60, 60) { _, _ -> 164 }, black = 64.0, white = 1064.0)
        assertEquals(0.1, r.y, 1e-9)
    }

    @Test fun belowBlackNoiseIsNotClampedPerSite() {
        val data = frame(60, 60) { x, y ->
            if (x % 2 == 0 && y % 2 == 0) 62 else if (x % 2 == 1 && y % 2 == 1) 70 else 64
        }
        val r = measure(data, black = 64.0, white = 1064.0)
        assertEquals(2.0 / 1000.0, r.y, 1e-9)
    }

    @Test fun allBelowBlackGivesZero() {
        val r = measure(frame(60, 60) { _, _ -> 10 }, black = 64.0, white = 1064.0)
        assertEquals(0.0, r.y, 0.0)
        r.cells.forEach { assertEquals(0.0, it.y, 0.0) }
    }

    @Test fun clipCountsGroupWithAnySiteAt98Percent() {
        // GBRG: red sits at odd row, even column. Clip the red site of the left half.
        val data = frame(60, 60) { x, y -> if (y % 2 == 1 && x % 2 == 0 && x < 30) 980 else 100 }
        assertEquals(0.5, measure(data).clip, 1e-9)
    }

    @Test fun justBelow98PercentIsNotClipped() {
        val data = frame(60, 60) { x, y -> if (y % 2 == 1 && x % 2 == 0) 979 else 100 }
        assertEquals(0.0, measure(data).clip, 0.0)
    }

    @Test fun gainDividesValues() {
        val r = measure(frame(60, 60) { _, _ -> 400 }, gain = { _, _ -> 2.0 })
        assertEquals(0.2, r.y, 1e-9)
    }

    @Test fun valuesAboveSignedShortRangeReadAsUnsigned() {
        val r = measure(frame(60, 60) { _, _ -> 40000 }, white = 65535.0)
        assertEquals(40000.0 / 65535.0, r.y, 1e-9)
    }

    @Test fun cellsFollowUprightLayout() {
        val data = frame(60, 60) { x, y -> if (x < 20 && y >= 40) 800 else 100 }
        val r = measure(data, turns = 1)
        assertEquals(0.8, r.cells[0].y, 1e-9)
        assertEquals(0.1, r.cells[8].y, 1e-9)
    }

    @Test fun tinyCropStillFillsEveryCell() {
        val w = 4080
        val h = 3060
        val r = measureRaw(
            frame(w, h) { _, _ -> 100 }, w, h, w, Cfa.GBRG, 0.0, 1000.0,
            NormRect(0.5, 0.5, 0.01, 0.01), 1,
        )
        r.cells.forEachIndexed { i, c -> assertTrue("cell $i", c.groups > 0) }
    }

    @Test fun groupCountRespectsMaximum() {
        val w = 4080
        val h = 3060
        val r = measureRaw(frame(w, h) { _, _ -> 100 }, w, h, w, Cfa.GBRG, 0.0, 1000.0, full, 1)
        val total = r.cells.sumOf { it.groups }
        assertTrue("total $total", total in 1..100_000)
    }

    @Test fun rowStrideLargerThanWidthIsRespected() {
        val stride = 70
        val a = ShortArray(stride * 60) { i -> if (i % stride < 60) 500 else 9999 }
        val r = measureRaw(ShortBuffer.wrap(a), 60, 60, stride, Cfa.GBRG, 0.0, 1000.0, full, 0)
        assertEquals(0.5, r.y, 1e-9)
    }

    @Test fun siteLevelsReportEachBayerPosition() {
        val data = frame(100, 100) { x, y -> 10 * (1 + (x % 2) + 2 * (y % 2)) }
        val r = siteLevels(data, 100, 100, 100, size = 40)
        assertEquals(listOf(10.0, 20.0, 30.0, 40.0), r.mean.toList())
        assertEquals(listOf(0.0, 0.0, 0.0, 0.0), r.sd.toList())
        assertEquals(0.0, r.zeroShare, 0.0)
    }

    @Test fun siteLevelsCountZeroSamples() {
        val data = frame(100, 100) { x, _ -> if (x % 2 == 0) 0 else 2 }
        val r = siteLevels(data, 100, 100, 100, size = 40)
        assertEquals(0.5, r.zeroShare, 1e-9)
        assertEquals(1.0, (r.mean[0] + r.mean[1]) / 2, 1e-9)
    }
}
