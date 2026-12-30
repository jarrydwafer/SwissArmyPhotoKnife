package com.jarrydwafer.meter

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameGeometryTest {

    @Test fun portraitOnS24IsOneTurn() = assertEquals(1, quarterTurns(90, 0))

    @Test fun landscapeIsZeroTurns() = assertEquals(0, quarterTurns(90, 90))

    @Test fun uprightTopLeftMapsToSensor() {
        val r = uprightToSensor(NormRect(0.0, 0.0, 0.5, 0.25), 1)
        assertEquals(0.0, r.x, 1e-9)
        assertEquals(0.5, r.y, 1e-9)
        assertEquals(0.25, r.w, 1e-9)
        assertEquals(0.5, r.h, 1e-9)
    }

    @Test fun roundTripForAllTurns() {
        for (turns in 0..3) {
            val small = NormRect(0.3, 0.4, 0.0, 0.0)
            val (ux, uy) = sensorToUpright(small.x, small.y, turns)
            val back = uprightToSensor(NormRect(ux, uy, 0.0, 0.0), turns)
            assertEquals("x, turns $turns", small.x, back.x, 1e-9)
            assertEquals("y, turns $turns", small.y, back.y, 1e-9)
        }
    }

    @Test fun spotCellStaysUnderFingerWhenRotated() {
        val upright = NormRect(0.1, 0.2, 0.6, 0.6)
        val cx = upright.x + upright.w * 2.5 / 3
        val cy = upright.y + upright.h * 0.5 / 3
        for (turns in 0..3) {
            val s = uprightToSensor(NormRect(cx, cy, 0.0, 0.0), turns)
            val (ux, uy) = sensorToUpright(s.x, s.y, turns)
            assertEquals("turns $turns", 2, cellIndex(ux, uy, upright))
        }
    }

    @Test fun cellIndexClampsEdges() =
        assertEquals(8, cellIndex(1.0, 1.0, NormRect(0.0, 0.0, 1.0, 1.0)))

    @Test fun previewTablesMatchDirectMappingForEveryTurn() {
        val crop = NormRect(0.2, 0.1, 0.5, 0.7)
        val w = 40
        val h = 56
        val imageW = 1440
        val imageH = 1080
        val stride = 1500
        for (turns in 0..3) {
            val t = previewTables(w, h, crop, turns, imageW, imageH, stride, 1)
            for (row in 0 until h) for (col in 0 until w) {
                val ux = crop.x + crop.w * (col + 0.5) / w
                val uy = crop.y + crop.h * (row + 0.5) / h
                val expected = withUpright(ux, uy, 4 - turns) { sx, sy ->
                    val px = (sx * imageW).toInt().coerceIn(0, imageW - 1)
                    val py = (sy * imageH).toInt().coerceIn(0, imageH - 1)
                    py * stride + px
                }
                assertEquals("turns $turns $col,$row", expected, t.column[col] + t.row[row])
            }
        }
    }
}
