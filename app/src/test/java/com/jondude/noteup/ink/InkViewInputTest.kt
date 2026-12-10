package com.jondude.noteup.ink

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.jondude.noteup.data.PAGE_H
import com.jondude.noteup.data.PAGE_W
import com.jondude.noteup.data.Stroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Feeds the writing surface the same touch sequences a Galaxy Tab sends when you write with the S Pen while
 * your hand rests on the screen. The view is laid out at page size, so screen and page coordinates match.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InkViewInputTest {

    private lateinit var ink: InkView
    private var saved: List<Stroke> = emptyList()

    private class P(val id: Int, val tool: Int, val x: Float, val y: Float, val pressure: Float = 0.5f, val size: Float = 8f)

    private var downTime = 0L

    private fun ev(t: Long, action: Int, ps: List<P>, buttons: Int = 0): MotionEvent {
        val props = ps.map { MotionEvent.PointerProperties().apply { id = it.id; toolType = it.tool } }.toTypedArray()
        val coords = ps.map {
            MotionEvent.PointerCoords().apply { x = it.x; y = it.y; pressure = it.pressure; touchMajor = it.size; touchMinor = it.size; size = 0.1f }
        }.toTypedArray()
        return MotionEvent.obtain(downTime, t, action, ps.size, props, coords, 0, buttons, 1f, 1f, 0, 0, 0x1002, 0)
    }

    private fun ptrDown(index: Int) = MotionEvent.ACTION_POINTER_DOWN or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
    private fun ptrUp(index: Int) = MotionEvent.ACTION_POINTER_UP or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

    private fun send(e: MotionEvent) { ink.onTouchEvent(e); e.recycle() }

    @Before fun setUp() {
        ink = InkView(ApplicationProvider.getApplicationContext())
        ink.predictOn = false
        ink.shapeSnap = false
        ink.checkboxInk = false
        ink.scribbleErase = false
        ink.onStrokesChanged = { saved = it }
        ink.measure(
            View.MeasureSpec.makeMeasureSpec(PAGE_W.toInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(PAGE_H.toInt(), View.MeasureSpec.EXACTLY),
        )
        ink.layout(0, 0, PAGE_W.toInt(), PAGE_H.toInt())
        ink.setContent(emptyList(), emptyList())
    }

    private val PEN = MotionEvent.TOOL_TYPE_STYLUS
    private val FINGER = MotionEvent.TOOL_TYPE_FINGER

    /** A plain pen stroke from (x1, y) to (x2, y). */
    private fun penLine(x1: Float, x2: Float, y: Float, t0: Long, pressure: Float = 0.6f, buttons: Int = 0) {
        downTime = t0
        send(ev(t0, MotionEvent.ACTION_DOWN, listOf(P(0, PEN, x1, y, pressure)), buttons))
        var t = t0
        var x = x1
        val step = (x2 - x1) / 10f
        repeat(10) { x += step; t += 8; send(ev(t, MotionEvent.ACTION_MOVE, listOf(P(0, PEN, x, y, pressure)), buttons)) }
        send(ev(t + 8, MotionEvent.ACTION_UP, listOf(P(0, PEN, x2, y, pressure)), buttons))
    }

    @Test fun penWritesWithItsOwnPressure() {
        penLine(100f, 300f, 200f, 1_000, pressure = 0.85f)
        val s = ink.currentStrokes().single()
        assertTrue(s.pts.size >= 9)
        assertEquals(0.85f, s.pts[2], 0.001f)
    }

    /** The bug Jon hit: the hand touches first, so it was pointer 0 and the pen was ignored or drew from the palm. */
    @Test fun handTouchingFirstDoesNotStealThePen() {
        downTime = 1_000
        val hand = P(0, FINGER, 600f, 900f)
        send(ev(1_000, MotionEvent.ACTION_DOWN, listOf(hand)))
        send(ev(1_050, ptrDown(1), listOf(hand, P(1, PEN, 100f, 200f, 0.7f))))
        var t = 1_050L
        for (x in listOf(140f, 180f, 220f, 260f, 300f)) {
            t += 8
            send(ev(t, MotionEvent.ACTION_MOVE, listOf(P(0, FINGER, 602f, 901f), P(1, PEN, x, 200f, 0.7f))))
        }
        send(ev(t + 8, ptrUp(1), listOf(hand, P(1, PEN, 300f, 200f, 0.7f))))
        send(ev(t + 400, MotionEvent.ACTION_UP, listOf(hand)))

        val s = ink.currentStrokes().single()
        var i = 0
        while (i < s.pts.size) {
            assertEquals("ink must follow the pen, not the hand", 200f, s.pts[i + 1], 0.5f)
            assertEquals(0.7f, s.pts[i + 2], 0.001f)
            i += 3
        }
        assertEquals(300f, s.pts[s.pts.size - 3], 0.5f)
    }

    @Test fun handLandingWhileWritingIsIgnored() {
        downTime = 1_000
        send(ev(1_000, MotionEvent.ACTION_DOWN, listOf(P(0, PEN, 100f, 300f))))
        send(ev(1_010, MotionEvent.ACTION_MOVE, listOf(P(0, PEN, 150f, 300f))))
        send(ev(1_020, ptrDown(1), listOf(P(0, PEN, 160f, 300f), P(1, FINGER, 700f, 1000f, size = 60f))))
        send(ev(1_030, MotionEvent.ACTION_MOVE, listOf(P(0, PEN, 250f, 300f), P(1, FINGER, 720f, 1010f, size = 60f))))
        send(ev(1_040, ptrUp(1), listOf(P(0, PEN, 250f, 300f), P(1, FINGER, 720f, 1010f, size = 60f))))
        send(ev(1_050, MotionEvent.ACTION_UP, listOf(P(0, PEN, 300f, 300f))))
        val s = ink.currentStrokes().single()
        assertEquals(300f, s.pts[s.pts.size - 3], 0.5f)
    }

    @Test fun fingerDoesNotWriteInPenOnlyMode() {
        downTime = 1_000
        send(ev(1_000, MotionEvent.ACTION_DOWN, listOf(P(0, FINGER, 100f, 500f))))
        send(ev(1_020, MotionEvent.ACTION_MOVE, listOf(P(0, FINGER, 140f, 520f))))
        send(ev(1_040, MotionEvent.ACTION_UP, listOf(P(0, FINGER, 160f, 530f))))
        assertTrue(ink.currentStrokes().isEmpty())
    }

    @Test fun fingerWritesWhenAllowed() {
        ink.stylusOnly = false
        downTime = 1_000
        send(ev(1_000, MotionEvent.ACTION_DOWN, listOf(P(0, FINGER, 100f, 500f))))
        send(ev(1_300, MotionEvent.ACTION_MOVE, listOf(P(0, FINGER, 200f, 500f))))
        send(ev(1_340, MotionEvent.ACTION_UP, listOf(P(0, FINGER, 250f, 500f))))
        val s = ink.currentStrokes().single()
        assertEquals("finger ink has even width", 0.5f, s.pts[2], 0f)
    }

    @Test fun holdingTheSideButtonErases() {
        penLine(100f, 400f, 300f, 1_000)
        assertEquals(1, ink.currentStrokes().size)
        // a stroke across it with the S Pen button held
        downTime = 5_000
        val b = MotionEvent.BUTTON_STYLUS_PRIMARY
        send(ev(5_000, MotionEvent.ACTION_DOWN, listOf(P(0, PEN, 250f, 200f)), b))
        send(ev(5_010, MotionEvent.ACTION_MOVE, listOf(P(0, PEN, 250f, 300f)), b))
        send(ev(5_020, MotionEvent.ACTION_MOVE, listOf(P(0, PEN, 250f, 400f)), b))
        send(ev(5_030, MotionEvent.ACTION_UP, listOf(P(0, PEN, 250f, 400f)), b))
        assertTrue(ink.currentStrokes().isEmpty())
        assertTrue(saved.isEmpty())
        assertTrue("erasing can be undone", ink.undo())
        assertEquals(1, ink.currentStrokes().size)
    }

    /** Some Samsung builds report the S Pen button as the secondary (right-click) button. */
    @Test fun samsungSecondaryButtonAlsoErases() {
        penLine(100f, 400f, 300f, 1_000)
        downTime = 5_000
        val b = MotionEvent.BUTTON_SECONDARY
        send(ev(5_000, MotionEvent.ACTION_DOWN, listOf(P(0, PEN, 250f, 250f)), b))
        send(ev(5_010, MotionEvent.ACTION_MOVE, listOf(P(0, PEN, 250f, 350f)), b))
        send(ev(5_020, MotionEvent.ACTION_UP, listOf(P(0, PEN, 250f, 350f)), b))
        assertTrue(ink.currentStrokes().isEmpty())
    }

    @Test fun pressingTheButtonMidStrokeKeepsWhatWasWritten() {
        penLine(100f, 400f, 600f, 1_000) // something to erase later in the same gesture
        downTime = 5_000
        send(ev(5_000, MotionEvent.ACTION_DOWN, listOf(P(0, PEN, 100f, 300f))))
        send(ev(5_010, MotionEvent.ACTION_MOVE, listOf(P(0, PEN, 150f, 300f))))
        send(ev(5_020, MotionEvent.ACTION_MOVE, listOf(P(0, PEN, 200f, 300f))))
        val b = MotionEvent.BUTTON_STYLUS_PRIMARY
        send(ev(5_030, MotionEvent.ACTION_MOVE, listOf(P(0, PEN, 250f, 500f)), b))
        send(ev(5_040, MotionEvent.ACTION_MOVE, listOf(P(0, PEN, 250f, 600f)), b))
        send(ev(5_050, MotionEvent.ACTION_UP, listOf(P(0, PEN, 250f, 650f)), b))
        val left = ink.currentStrokes().single()
        assertEquals(300f, left.pts[1], 0.5f)
    }

    @Test fun buttonCanSelectInstead() {
        ink.penButton = PenButton.SELECT
        var picked: Set<String> = emptySet()
        ink.onLasso = { ids, _ -> picked = ids }
        penLine(200f, 300f, 300f, 1_000)
        val id = ink.currentStrokes().single().id
        downTime = 5_000
        val b = MotionEvent.BUTTON_STYLUS_PRIMARY
        val loop = listOf(150f to 250f, 350f to 250f, 350f to 350f, 150f to 350f, 150f to 250f)
        send(ev(5_000, MotionEvent.ACTION_DOWN, listOf(P(0, PEN, loop[0].first, loop[0].second)), b))
        var t = 5_000L
        loop.drop(1).forEach { (x, y) -> t += 10; send(ev(t, MotionEvent.ACTION_MOVE, listOf(P(0, PEN, x, y)), b)) }
        send(ev(t + 10, MotionEvent.ACTION_UP, listOf(P(0, PEN, 150f, 250f)), b))
        assertEquals(setOf(id), picked)
        assertEquals(1, ink.currentStrokes().size)
    }

    @Test fun eraserEndOfPenErases() {
        penLine(100f, 400f, 300f, 1_000)
        downTime = 5_000
        val E = MotionEvent.TOOL_TYPE_ERASER
        send(ev(5_000, MotionEvent.ACTION_DOWN, listOf(P(0, E, 250f, 250f))))
        send(ev(5_010, MotionEvent.ACTION_MOVE, listOf(P(0, E, 250f, 350f))))
        send(ev(5_020, MotionEvent.ACTION_UP, listOf(P(0, E, 250f, 350f))))
        assertTrue(ink.currentStrokes().isEmpty())
    }

    @Test fun twoFingerTapUndoesThreeFingerTapRedoes() {
        var two = 0
        var three = 0
        ink.onTwoFingerTap = { two++ }
        ink.onThreeFingerTap = { three++ }
        downTime = 10_000
        send(ev(10_000, MotionEvent.ACTION_DOWN, listOf(P(0, FINGER, 400f, 600f))))
        send(ev(10_020, ptrDown(1), listOf(P(0, FINGER, 400f, 600f), P(1, FINGER, 500f, 600f))))
        send(ev(10_100, ptrUp(1), listOf(P(0, FINGER, 400f, 600f), P(1, FINGER, 500f, 600f))))
        send(ev(10_110, MotionEvent.ACTION_UP, listOf(P(0, FINGER, 400f, 600f))))
        assertEquals(1, two)

        downTime = 20_000
        val a = P(0, FINGER, 400f, 600f); val b = P(1, FINGER, 500f, 600f); val c = P(2, FINGER, 600f, 600f)
        send(ev(20_000, MotionEvent.ACTION_DOWN, listOf(a)))
        send(ev(20_010, ptrDown(1), listOf(a, b)))
        send(ev(20_020, ptrDown(2), listOf(a, b, c)))
        send(ev(20_100, ptrUp(2), listOf(a, b, c)))
        send(ev(20_110, ptrUp(1), listOf(a, b)))
        send(ev(20_120, MotionEvent.ACTION_UP, listOf(a)))
        assertEquals(1, three)
        assertEquals(1, two)
    }

    @Test fun fingersRightAfterThePenAreIgnored() {
        var swipes = 0
        ink.onSwipe = { swipes++ }
        penLine(100f, 200f, 200f, 1_000)
        // the side of the hand sweeps across the page just after the pen lifts
        downTime = 1_200
        send(ev(1_200, MotionEvent.ACTION_DOWN, listOf(P(0, FINGER, 800f, 700f))))
        send(ev(1_260, MotionEvent.ACTION_MOVE, listOf(P(0, FINGER, 500f, 705f))))
        send(ev(1_300, MotionEvent.ACTION_UP, listOf(P(0, FINGER, 400f, 705f))))
        assertEquals(0, swipes)
        // a real swipe a moment later turns the page
        downTime = 5_000
        send(ev(5_000, MotionEvent.ACTION_DOWN, listOf(P(0, FINGER, 800f, 700f))))
        send(ev(5_060, MotionEvent.ACTION_MOVE, listOf(P(0, FINGER, 500f, 705f))))
        send(ev(5_100, MotionEvent.ACTION_UP, listOf(P(0, FINGER, 400f, 705f))))
        assertEquals(1, swipes)
    }

    @Test fun palmSizedTouchIsIgnored() {
        var swipes = 0
        ink.onSwipe = { swipes++ }
        downTime = 5_000
        send(ev(5_000, MotionEvent.ACTION_DOWN, listOf(P(0, FINGER, 800f, 700f, size = 200f))))
        send(ev(5_060, MotionEvent.ACTION_MOVE, listOf(P(0, FINGER, 500f, 705f, size = 200f))))
        send(ev(5_100, MotionEvent.ACTION_UP, listOf(P(0, FINGER, 400f, 705f, size = 200f))))
        assertEquals(0, swipes)
    }

    @Test fun selectedInkCanBeDraggedAndUndone() {
        penLine(200f, 300f, 300f, 1_000)
        val before = ink.currentStrokes().single()
        ink.tool = Tool.LASSO
        downTime = 2_000
        val loop = listOf(150f to 250f, 350f to 250f, 350f to 350f, 150f to 350f, 150f to 250f)
        send(ev(2_000, MotionEvent.ACTION_DOWN, listOf(P(0, PEN, loop[0].first, loop[0].second))))
        var t = 2_000L
        loop.drop(1).forEach { (x, y) -> t += 10; send(ev(t, MotionEvent.ACTION_MOVE, listOf(P(0, PEN, x, y)))) }
        send(ev(t + 10, MotionEvent.ACTION_UP, listOf(P(0, PEN, 150f, 250f))))
        assertTrue(ink.hasSelection())
        // drag from inside the selection
        downTime = 3_000
        send(ev(3_000, MotionEvent.ACTION_DOWN, listOf(P(0, PEN, 250f, 300f))))
        send(ev(3_020, MotionEvent.ACTION_MOVE, listOf(P(0, PEN, 300f, 400f))))
        send(ev(3_040, MotionEvent.ACTION_UP, listOf(P(0, PEN, 350f, 500f))))
        val after = ink.currentStrokes().single()
        assertEquals(before.pts[0] + 100f, after.pts[0], 0.5f)
        assertEquals(before.pts[1] + 200f, after.pts[1], 0.5f)
        assertTrue(ink.undo())
        assertEquals(before.pts[1], ink.currentStrokes().single().pts[1], 0.01f)
    }

    @Test fun drawsToASoftwareCanvasForExport() {
        penLine(100f, 400f, 300f, 1_000)
        val bmp = Bitmap.createBitmap(500, 707, Bitmap.Config.ARGB_8888)
        ink.measure(View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(707, View.MeasureSpec.EXACTLY))
        ink.layout(0, 0, 500, 707)
        ink.draw(Canvas(bmp))
    }
}
