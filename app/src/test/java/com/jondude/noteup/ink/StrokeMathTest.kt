package com.jondude.noteup.ink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StrokeMathTest {

    @Test fun harderPressMakesWiderLine() {
        val light = StrokeMath.widthFor(3.5f, 0.1f)
        val hard = StrokeMath.widthFor(3.5f, 1f)
        assertTrue(hard > light * 2)
    }

    @Test fun pressureOffGivesEvenWidth() {
        assertEquals(StrokeMath.widthFor(3.5f, 0.1f, false), StrokeMath.widthFor(3.5f, 1f, false), 0.0001f)
    }

    @Test fun fingersAndMiceGetMiddlePressure() {
        assertEquals(0.5f, StrokeMath.normalizePressure(1f, isPen = false), 0f)
        assertEquals(0.05f, StrokeMath.normalizePressure(0f, isPen = true), 0f)
        assertEquals(1f, StrokeMath.normalizePressure(1.7f, isPen = true), 0f)
        assertEquals(0.05f, StrokeMath.normalizePressure(Float.NaN, isPen = true), 0f)
    }

    @Test fun smoothingKeepsEndsAndFillsGaps() {
        val pts = floatArrayOf(0f, 0f, 0.5f, 50f, 0f, 0.5f, 100f, 40f, 0.5f)
        val r = StrokeMath.renderPoints(pts)
        assertEquals(0f, r[0], 0f)
        assertEquals(0f, r[1], 0f)
        assertEquals(100f, r[r.size - 3], 0f)
        assertEquals(40f, r[r.size - 2], 0f)
        assertTrue("curve should be subdivided", r.size / 3 > 10)
        var i = 3
        while (i < r.size) {
            val d = Math.hypot((r[i] - r[i - 3]).toDouble(), (r[i + 1] - r[i - 2]).toDouble())
            assertTrue("segment too long: $d", d < 12.0)
            i += 3
        }
    }

    @Test fun segmentRunsCoverEverySegment() {
        val pts = FloatArray(30) { i -> when (i % 3) { 0 -> i * 3f; 1 -> 0f; else -> (i / 3) / 10f } }
        val r = StrokeMath.renderPoints(pts)
        val runs = StrokeMath.segmentRuns(r, 3.5f, true)
        val segs = runs.sumOf { it.second.size / 4 }
        assertEquals(r.size / 3 - 1, segs)
        assertTrue("pressure changes should give several widths", runs.size > 1)
    }

    @Test fun eraserCatchesFastSwipeBetweenSamples() {
        val stroke = floatArrayOf(0f, 50f, 0.5f, 100f, 50f, 0.5f)
        // the eraser sample lands on the line between the two stored points
        assertTrue(StrokeMath.touches(stroke, 50f, 52f, 6f))
        assertFalse(StrokeMath.touches(stroke, 50f, 80f, 6f))
    }

    @Test fun translateMovesOnlyPositions() {
        val moved = StrokeMath.translate(floatArrayOf(1f, 2f, 0.7f), 10f, 20f)
        assertEquals(11f, moved[0], 0f)
        assertEquals(22f, moved[1], 0f)
        assertEquals(0.7f, moved[2], 0f)
    }
}
