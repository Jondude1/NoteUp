package com.jondude.noteup.ink

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Region
import android.graphics.RenderNode
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jondude.noteup.data.MarginNote
import com.jondude.noteup.data.PAGE_H
import com.jondude.noteup.data.PAGE_W
import com.jondude.noteup.data.PageText
import com.jondude.noteup.data.Stroke
import com.jondude.noteup.data.Template
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class Tool { PEN, MARKER, ERASER, LASSO, PLAY }

/** What holding the S Pen's side button does while writing. */
enum class PenButton { ERASE, SELECT }

/**
 * The writing surface. A plain View (not Compose) so S Pen input goes straight to the canvas with unbuffered
 * dispatch. Everything is stored in page units (see PAGE_W/PAGE_H).
 *
 * Input rules (S Pen first):
 *  - The pen is found by its tool type in every event, at any pointer index. A palm that touched first never
 *    takes over the stroke, and the pen's own pressure and side button are always the ones read.
 *  - While the pen is touching, hovering, or was just lifted, finger contacts are the hand holding it and are ignored.
 *  - Wide contacts (a palm) and touches Android itself cancels as a palm are ignored for the rest of that touch.
 *  - Fingers: swipe to turn pages, one finger drags when zoomed, pinch zooms, two-finger tap undoes,
 *    three-finger tap redoes. In "fingers can write" mode a single finger writes too.
 *
 * Drawing: each stroke is recorded once into its own hardware display list (RenderNode), in page units.
 * Zoom and pan only change the transform, so ink stays sharp at every zoom level and nothing is re-drawn
 * while pinching. Software canvases (exports, tests) get the same drawing without display lists.
 */
@SuppressLint("ViewConstructor")
class InkView(context: Context) : View(context) {

    // ---- public state ----
    var template: Template = Template.LINED
        set(v) { field = v; invalidateContent() }
    var tool: Tool = Tool.PEN
        set(v) { field = v; if (v != Tool.LASSO) clearSelection(); invalidate() }
    var penWidth = 3.5f
    /** Only the S Pen writes; fingers navigate. When false, a single finger writes too (the pen still wins). */
    var stylusOnly = true
    /** 0 = black, 1 = dark gray, 2 = light gray */
    var inkColor = 0
    /** Line width follows pen pressure. */
    var pressureOn = true
    /** What the S Pen side button does while held. */
    var penButton = PenButton.ERASE
    /** Draw a short predicted tail ahead of the pen to hide display lag. */
    var predictOn = true
    /** Hold the pen still at the end of a stroke to snap it to a clean line or shape. */
    var shapeSnap = true
    /** A small square drawn with the pen becomes a tickable check box (linked to a task). */
    var checkboxInk = true
    /** Scribbling back and forth over ink wipes it out. */
    var scribbleErase = true

    /** Imported PDF page drawn behind the ink. */
    var background: Bitmap? = null
        set(v) { field = v; invalidateContent() }
    var texts: List<PageText> = emptyList()
        set(v) { field = v; invalidateContent() }

    /** While recording, returns (recordingId, current audio ms) so strokes get linked to the audio. */
    var recordingClock: (() -> Pair<String, Long>?)? = null

    /** During playback: strokes written after this point are drawn faded ("ink replay"). */
    var playhead: Pair<String, Long>? = null
        set(v) { field = v; invalidateContent() }

    var onStrokesChanged: ((List<Stroke>) -> Unit)? = null
    var onLasso: ((ids: Set<String>, bounds: RectF) -> Unit)? = null
    var onSeek: ((recId: String, ms: Long) -> Unit)? = null
    var onAnnotationTap: ((MarginNote) -> Unit)? = null
    /** Finger swipe: +1 = next page, -1 = previous. */
    var onSwipe: ((Int) -> Unit)? = null
    /** A check box was ticked or unticked (the stroke already carries the new state). */
    var onBoxToggle: ((Stroke) -> Unit)? = null
    /** Quick tap with two fingers (undo) or three fingers (redo). */
    var onTwoFingerTap: (() -> Unit)? = null
    var onThreeFingerTap: (() -> Unit)? = null
    /** The first time an active pen (S Pen) is seen. */
    var onPenSeen: (() -> Unit)? = null
    /** Selected ink was dragged to a new place (bounds are the new selection). */
    var onSelectionMoved: ((RectF) -> Unit)? = null

    private var strokes: MutableList<Stroke> = mutableListOf()
    private var annotations: List<MarginNote> = emptyList()
    private val undoStack = ArrayDeque<List<Stroke>>()
    private val redoStack = ArrayDeque<List<Stroke>>()

    fun setContent(s: List<Stroke>, a: List<MarginNote>) {
        cancelLive()
        strokes = s.toMutableList()
        annotations = a
        undoStack.clear(); redoStack.clear()
        clearSelection()
        releaseNodes()
        showPageTop()
        invalidateContent()
    }

    fun setAnnotations(a: List<MarginNote>) { annotations = a; invalidateContent() }

    fun canUndo() = undoStack.isNotEmpty()
    fun canRedo() = redoStack.isNotEmpty()

    fun undo(): Boolean {
        val prev = undoStack.removeLastOrNull() ?: return false
        redoStack.addLast(strokes.toList())
        strokes = prev.toMutableList()
        clearSelection()
        changed()
        return true
    }

    fun redo(): Boolean {
        val next = redoStack.removeLastOrNull() ?: return false
        undoStack.addLast(strokes.toList())
        strokes = next.toMutableList()
        clearSelection()
        changed()
        return true
    }

    /** Swap some strokes for others in one undoable step (diagram cleanup). */
    fun replaceStrokes(remove: Set<String>, add: List<Stroke>) {
        snapshot()
        strokes.removeAll { it.id in remove }
        strokes.addAll(add)
        clearSelection()
        changed()
    }

    fun currentStrokes(): List<Stroke> = strokes.toList()

    /** Edits strokes in place without an undo step (linking a check box to its task, ticks made in the Tasks tab). */
    fun updateStrokes(ids: Set<String>, f: (Stroke) -> Stroke) {
        var any = false
        for (i in strokes.indices) {
            if (strokes[i].id in ids) { strokes[i] = f(strokes[i]); any = true }
        }
        if (any) changed()
    }

    fun deleteStrokes(ids: Set<String>) {
        if (ids.isEmpty()) return
        snapshot()
        strokes.removeAll { it.id in ids }
        clearSelection()
        changed()
    }

    fun clearSelection() {
        if (selection == null && selectionIds.isEmpty()) return
        selection = null; selectionIds = emptySet()
        invalidate()
    }

    fun hasSelection() = selection != null

    // ---- geometry ----
    // Current transform (page units -> view pixels). fit* is the "whole page visible" view.
    private var scale = 1f
    private var offX = 0f
    private var offY = 0f
    private var fitScale = 1f

    /** Called with the zoom factor (1 = whole page fits) whenever it changes. */
    var onZoomChanged: ((Float) -> Unit)? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w == 0 || h == 0) return
        val oldFit = fitScale
        fitScale = min(w / PAGE_W, h / PAGE_H)
        if (oldw == 0 || oldh == 0) {
            scale = fitScale
            offX = 0f; offY = 0f
            clampPan()
            onZoomChanged?.invoke(1f)
            invalidate()
            return
        }
        val zoom = if (oldFit > 0f) scale / oldFit else 1f
        // keep the page point that was in the middle of the view in the middle after a rotation or split-screen resize
        val cx = toPageX(oldw / 2f)
        val cy = toPageY(oldh / 2f)
        scale = fitScale * zoom.coerceIn(1f, MAX_ZOOM)
        offX = w / 2f - cx * scale
        offY = h / 2f - cy * scale
        clampPan()
        onZoomChanged?.invoke(zoomFactor())
        invalidate()
    }

    fun zoomFactor() = if (fitScale > 0f) scale / fitScale else 1f
    private fun isZoomed() = scale > fitScale * 1.02f

    /** Keeps the page from being dragged away: centred when smaller than the view, edge-to-edge when larger. */
    private fun clampPan() {
        val pw = PAGE_W * scale
        val ph = PAGE_H * scale
        offX = if (pw <= width) (width - pw) / 2f else offX.coerceIn(width - pw, 0f)
        offY = if (ph <= height) (height - ph) / 2f else offY.coerceIn(height - ph, 0f)
    }

    /** Zoom to [newScale] keeping the page point under (fx, fy) where it is. */
    private fun zoomAround(newScale: Float, fx: Float, fy: Float) {
        if (fitScale <= 0f) return
        val s = newScale.coerceIn(fitScale, fitScale * MAX_ZOOM)
        val k = s / scale
        offX = fx - (fx - offX) * k
        offY = fy - (fy - offY) * k
        scale = s
        clampPan()
        onZoomChanged?.invoke(zoomFactor())
        invalidate()
    }

    /** Buttons: one step in or out around the middle of the view. */
    fun zoomStep(direction: Int) {
        zoomAround(scale * if (direction > 0) 1.35f else 1f / 1.35f, width / 2f, height / 2f)
        if (zoomFactor() < 1.02f) resetZoom()
    }

    fun resetZoom() {
        scale = fitScale
        offX = 0f; offY = 0f
        clampPan()
        onZoomChanged?.invoke(1f)
        invalidate()
    }

    /** New page: keep the zoom level, but start at the top of the page. */
    private fun showPageTop() {
        if (width == 0 || !isZoomed()) return
        offY = 0f
        clampPan()
    }

    private fun toPageX(x: Float) = (x - offX) / scale
    private fun toPageY(y: Float) = (y - offY) / scale

    /** Page-to-screen transform (scale, x offset, y offset), readable from Compose so sticky notes follow zoom and pan. */
    class Xf(val scale: Float, val offX: Float, val offY: Float)
    var xf by mutableStateOf(Xf(1f, 0f, 0f))
        private set

    /** The page point at the middle of what's on screen. */
    fun viewCenterPage(): Pair<Float, Float> =
        toPageX(width / 2f).coerceIn(0f, PAGE_W) to toPageY(height / 2f).coerceIn(0f, PAGE_H)

    // ---- paints (all widths in page units) ----
    private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val grayPaints = arrayOf(
        inkPaint,
        Paint(inkPaint).apply { color = Color.rgb(85, 85, 85) },
        Paint(inkPaint).apply { color = Color.rgb(160, 160, 160) },
    )
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.SQUARE; strokeJoin = Paint.Join.ROUND
        color = Color.argb(70, 0, 0, 0)
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
    }
    private val bgPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val paperPaint = Paint().apply { color = Color.WHITE }
    private val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(200, 200, 200); strokeWidth = 1.2f }
    private val marginPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(150, 150, 150); strokeWidth = 1.6f }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(150, 150, 150) }
    private val edgePaint = Paint().apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2f }
    private val outsideColor = Color.rgb(236, 236, 232)
    private val lassoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
    }
    private val hoverPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 1.5f }
    private val hoverFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(30, 0, 0, 0) }
    private val notePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC); textSize = 22f
    }
    private val noteLabelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD); letterSpacing = 0.15f; textSize = 11f
    }
    private val noteBarPaint = Paint().apply { color = Color.BLACK }

    private fun paintFor(s: Stroke) = grayPaints[s.color.coerceIn(0, 2)]

    // ---- display lists ----
    private var contentNode: Any? = null // RenderNode on API 29+
    private var contentDirty = true
    private val strokeNodes = HashMap<String, Any>()
    private val nodeOf = HashMap<String, Stroke>()

    /** Page rects (page units) of Claude's margin notes, for tapping them. */
    private val annotationRects = HashMap<String, RectF>()

    private fun invalidateContent() { contentDirty = true; invalidate() }

    private fun confirmHaptic() {
        performHapticFeedback(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY)
    }

    private fun releaseNodes() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        for (n in strokeNodes.values) (n as RenderNode).discardDisplayList()
        strokeNodes.clear(); nodeOf.clear()
        contentDirty = true
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun strokeNode(s: Stroke): RenderNode {
        val existing = strokeNodes[s.id] as RenderNode?
        if (existing != null && nodeOf[s.id] === s) return existing
        val node = existing ?: RenderNode("stroke").also {
            it.setPosition(0, 0, PAGE_W.toInt() + 1, PAGE_H.toInt() + 1)
            it.setClipToBounds(false)
        }
        val c = node.beginRecording()
        try { drawStrokeBody(c, s) } finally { node.endRecording() }
        strokeNodes[s.id] = node
        nodeOf[s.id] = s
        return node
    }

    private fun drawStrokeBody(c: Canvas, s: Stroke) {
        when {
            s.marker -> drawMarker(c, s.pts, s.width)
            else -> {
                drawInk(c, s.pts, s.width, paintFor(s))
                if (s.box && s.checked) drawTick(c, s)
            }
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun recordContent(): RenderNode {
        val node = (contentNode as RenderNode?) ?: RenderNode("page").also {
            it.setPosition(0, 0, PAGE_W.toInt() + 1, PAGE_H.toInt() + 1)
            it.setClipToBounds(false)
            contentNode = it
        }
        val c = node.beginRecording()
        try { drawPage(c, nodes = true) } finally { node.endRecording() }
        // forget display lists of strokes that are gone
        val live = strokes.mapTo(HashSet()) { it.id }
        val gone = strokeNodes.keys.filter { it !in live }
        for (id in gone) { (strokeNodes.remove(id) as RenderNode?)?.discardDisplayList(); nodeOf.remove(id) }
        contentDirty = false
        return node
    }

    /** Everything on the page, in page units. */
    private fun drawPage(c: Canvas, nodes: Boolean) {
        c.drawRect(0f, 0f, PAGE_W, PAGE_H, paperPaint)
        background?.let { bmp ->
            val s = min(PAGE_W / bmp.width, PAGE_H / bmp.height)
            val w = bmp.width * s
            val h = bmp.height * s
            c.drawBitmap(bmp, null, RectF(PAGE_W / 2 - w / 2, PAGE_H / 2 - h / 2, PAGE_W / 2 + w / 2, PAGE_H / 2 + h / 2), bgPaint)
        }
        drawTemplate(c)
        val ph = playhead
        val moving = if (movingSelection) selectionIds else emptySet()
        // highlighter under the ink
        for (pass in 0..1) {
            for (s in strokes) {
                if (s.marker != (pass == 0)) continue
                val faded = ph != null && !s.marker && (s.recId != ph.first || s.audioMs > ph.second)
                val dx = if (s.id in moving) moveDx else 0f
                val dy = if (s.id in moving) moveDy else 0f
                if (nodes && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val n = strokeNode(s)
                    n.setAlpha(if (faded) 0.25f else 1f)
                    n.setTranslationX(dx); n.setTranslationY(dy)
                    c.drawRenderNode(n)
                } else {
                    c.save()
                    c.translate(dx, dy)
                    if (faded) c.saveLayerAlpha(null, 64)
                    drawStrokeBody(c, s)
                    if (faded) c.restore()
                    c.restore()
                }
            }
        }
        drawTexts(c)
        drawAnnotations(c)
    }

    private fun drawTemplate(c: Canvas) {
        when (template) {
            Template.BLANK -> {}
            Template.LINED -> {
                var y = 120f
                while (y < PAGE_H - 40) { c.drawLine(40f, y, PAGE_W - 40, y, rulePaint); y += 48f }
                c.drawLine(110f, 60f, 110f, PAGE_H - 40, marginPaint)
            }
            Template.GRID -> {
                var x = 40f
                while (x <= PAGE_W - 40) { c.drawLine(x, 40f, x, PAGE_H - 40, rulePaint); x += 40f }
                var y = 40f
                while (y <= PAGE_H - 40) { c.drawLine(40f, y, PAGE_W - 40, y, rulePaint); y += 40f }
            }
            Template.DOTS -> {
                var y = 40f
                while (y <= PAGE_H - 40) {
                    var x = 40f
                    while (x <= PAGE_W - 40) { c.drawCircle(x, y, 1.8f, dotPaint); x += 40f }
                    y += 40f
                }
            }
            Template.CORNELL -> {
                var y = 160f
                while (y < 1150f) { c.drawLine(300f, y, PAGE_W - 40, y, rulePaint); y += 48f }
                c.drawLine(40f, 110f, PAGE_W - 40, 110f, marginPaint)
                c.drawLine(280f, 110f, 280f, 1170f, marginPaint)
                c.drawLine(40f, 1170f, PAGE_W - 40, 1170f, marginPaint)
            }
        }
    }

    /** Pressure-shaped, spline-smoothed ink. */
    private fun drawInk(c: Canvas, pts: FloatArray, width: Float, paint: Paint) {
        val n = pts.size / 3
        if (n == 0) return
        if (n == 1) {
            paint.strokeWidth = StrokeMath.widthFor(width, pts[2], pressureOn)
            c.drawPoint(pts[0], pts[1], paint)
            return
        }
        val render = StrokeMath.renderPoints(pts)
        for ((w, lines) in StrokeMath.segmentRuns(render, width, pressureOn)) {
            paint.strokeWidth = w
            c.drawLines(lines, paint)
        }
    }

    /** The hand-drawn tick inside a ticked check box. */
    private fun drawTick(c: Canvas, s: Stroke) {
        val t = InkGestures.tick(boundsOf(listOf(s)))
        val p = paintFor(s)
        p.strokeWidth = max(2f, s.width * 1.9f)
        c.drawLine(t[0], t[1], t[2], t[3], p)
        c.drawLine(t[4], t[5], t[6], t[7], p)
    }

    private fun drawMarker(c: Canvas, pts: FloatArray, width: Float) {
        if (pts.size < 3) return
        val path = Path()
        path.moveTo(pts[0], pts[1])
        var i = 3
        while (i < pts.size) { path.lineTo(pts[i], pts[i + 1]); i += 3 }
        if (pts.size == 3) path.lineTo(pts[0] + 1f, pts[1])
        markerPaint.strokeWidth = width
        c.drawPath(path, markerPaint)
    }

    private fun drawTexts(c: Canvas) {
        for (t in texts) {
            textPaint.textSize = t.size
            val w = max(40f, t.w).toInt()
            val layout = StaticLayout.Builder.obtain(t.text, 0, t.text.length, textPaint, w)
                .setAlignment(if (t.centered) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL)
                .build()
            c.save()
            c.translate(t.x, t.y - if (t.centered) layout.height / 2f else 0f)
            layout.draw(c)
            c.restore()
        }
    }

    private fun drawAnnotations(c: Canvas) {
        annotationRects.clear()
        for (a in annotations) {
            val w = max(80f, a.w).toInt()
            val layout = StaticLayout.Builder.obtain(a.text, 0, a.text.length, notePaint, w)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1.15f)
                .build()
            c.drawText("CLAUDE", a.x + 10f, a.y, noteLabelPaint)
            c.drawRect(a.x, a.y + 6f, a.x + 3f, a.y + 10f + layout.height, noteBarPaint)
            c.save()
            c.translate(a.x + 10f, a.y + 8f)
            layout.draw(c)
            c.restore()
            annotationRects[a.id] = RectF(a.x, a.y - 14f, a.x + 10f + w, a.y + 10f + layout.height)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val cur = xf
        if (cur.scale != scale || cur.offX != offX || cur.offY != offY) xf = Xf(scale, offX, offY)
        canvas.drawColor(outsideColor)
        canvas.save()
        canvas.translate(offX, offY)
        canvas.scale(scale, scale)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && canvas.isHardwareAccelerated) {
            val node = if (contentDirty || contentNode == null) recordContent() else contentNode as RenderNode
            canvas.drawRenderNode(node)
        } else {
            drawPage(canvas, nodes = false)
            contentDirty = false
        }
        drawLive(canvas)
        selection?.let {
            val pad = 8f / scale
            lassoPaint.strokeWidth = 2f / scale
            canvas.drawRect(it.left + moveDx - pad, it.top + moveDy - pad, it.right + moveDx + pad, it.bottom + moveDy + pad, lassoPaint)
        }
        canvas.restore()
        canvas.drawRect(offX, offY, offX + PAGE_W * scale, offY + PAGE_H * scale, edgePaint)
        drawHover(canvas)
    }

    private fun drawLive(c: Canvas) {
        if (live.size < 3 || liveErasing) return
        if (liveLasso) {
            val p = Path()
            p.moveTo(live[0], live[1])
            var i = 3
            while (i < live.size) { p.lineTo(live[i], live[i + 1]); i += 3 }
            lassoPaint.strokeWidth = 2f / scale
            c.drawPath(p, lassoPaint)
            return
        }
        val pts = if (predicted.size >= 3 && !liveSnapped) {
            FloatArray(live.size + predicted.size).also { a ->
                live.toArray().copyInto(a)
                predicted.toArray().copyInto(a, live.size)
            }
        } else live.toArray()
        if (tool == Tool.MARKER) drawMarker(c, pts, MARKER_WIDTH)
        else drawInk(c, pts, penWidth, grayPaints[inkColor.coerceIn(0, 2)])
    }

    /** Ring under a hovering pen: shows the eraser's reach, or a small dot where the pen tip will land. */
    private fun drawHover(c: Canvas) {
        if (!hovering || penStrokeId != -1 && !liveErasing) return
        val erasing = liveErasing || tool == Tool.ERASER || hoverButton && penButton == PenButton.ERASE
        when {
            erasing -> {
                val r = ERASE_RADIUS * scale
                c.drawCircle(hoverX, hoverY, r, hoverFill)
                c.drawCircle(hoverX, hoverY, r, hoverPaint)
            }
            tool == Tool.LASSO || hoverButton && penButton == PenButton.SELECT -> {
                c.drawLine(hoverX - 9f, hoverY, hoverX + 9f, hoverY, hoverPaint)
                c.drawLine(hoverX, hoverY - 9f, hoverX, hoverY + 9f, hoverPaint)
            }
            tool == Tool.PEN || tool == Tool.MARKER -> {
                val r = max(2f, StrokeMath.widthFor(if (tool == Tool.MARKER) MARKER_WIDTH else penWidth, 0.5f) * scale / 2f)
                c.drawCircle(hoverX, hoverY, r, hoverFill)
            }
            else -> {}
        }
    }

    // =====================================================================
    // input
    // =====================================================================

    private val live = FloatArrayList(1024)
    private val liveTimes = ArrayList<Long>(512)
    private val predicted = FloatArrayList(64)
    private var liveT0 = 0L
    private var liveErasing = false
    private var liveLasso = false
    private var liveIsPen = true
    private var liveAudio: Pair<String, Long>? = null
    private var erasedThisGesture = false
    private var lastEraseX = Float.NaN
    private var lastEraseY = Float.NaN
    private var selection: RectF? = null
    private var selectionIds: Set<String> = emptySet()

    // dragging selected ink
    private var movingSelection = false
    private var moveStartX = 0f
    private var moveStartY = 0f
    private var moveDx = 0f
    private var moveDy = 0f

    /** Pointer id of the pen (or writing finger) that is drawing, -1 when nothing draws. */
    private var penStrokeId = -1
    private var penDownX = 0f
    private var penDownY = 0f
    private var penDownT = 0L
    private var penUpT = 0L
    private var penTravel = 0f

    /** Last time an active pen touched or hovered; fingers near that moment are the hand holding it. */
    private var lastPenAt = Long.MIN_VALUE / 2
    private var hovering = false
    private var hoverX = 0f
    private var hoverY = 0f
    private var hoverButton = false
    var penSeen = false

    private val density = resources.displayMetrics.density
    /** A contact wider than this is a palm, not a fingertip. */
    private val palmPx = 34f * density

    private var predictor: Any? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val act = e.actionMasked
        val pen = findPen(e)
        if (pen >= 0) notePen(e.eventTime)
        if (predictOn && (pen >= 0 || penStrokeId != -1)) recordPrediction(e)

        // a finger was writing ("fingers can write") and the pen lands: that finger was the hand
        if (penStrokeId != -1 && !liveIsPen && act == MotionEvent.ACTION_POINTER_DOWN && isPenTool(e.getToolType(e.actionIndex))) {
            cancelLive()
        }
        // a finger was writing and a second finger lands right away: it's a pinch, not writing
        if (penStrokeId != -1 && !liveIsPen && act == MotionEvent.ACTION_POINTER_DOWN && !isPenTool(e.getToolType(e.actionIndex)) &&
            e.eventTime - liveT0 < 250) {
            cancelLive()
            handleFingers(e)
            return true
        }
        // 1) a stroke in progress keeps going, whatever else touches the glass
        if (penStrokeId != -1) {
            continueStroke(e)
            return true
        }
        // 2) the pen (or mouse) lands: it always wins, even if a palm got there first
        if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_POINTER_DOWN) {
            val i = e.actionIndex
            if (isPenTool(e.getToolType(i)) || isMouse(e, i)) {
                endFingers(cancel = true)
                if (tool == Tool.PLAY) { startPenTap(e, i); return true }
                startStroke(e, i, isPen = true)
                return true
            }
        }
        if (penTapId != -1) { continuePenTap(e); return true }
        // 3) everything else is fingers
        handleFingers(e)
        return true
    }

    override fun onHoverEvent(e: MotionEvent): Boolean {
        val tt = e.getToolType(0)
        if (!isPenTool(tt)) return super.onHoverEvent(e)
        notePen(e.eventTime)
        when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                hovering = true
                hoverX = e.x; hoverY = e.y
                hoverButton = buttonHeld(e)
            }
            MotionEvent.ACTION_HOVER_EXIT -> hovering = false
        }
        invalidate()
        return true
    }

    /** Mouse wheel (DeX or a keyboard cover's trackpad): pan when zoomed in, Ctrl + wheel zooms. */
    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            val v = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val h = e.getAxisValue(MotionEvent.AXIS_HSCROLL)
            if ((e.metaState and android.view.KeyEvent.META_CTRL_ON) != 0) {
                zoomAround(scale * if (v > 0) 1.15f else 1f / 1.15f, e.x, e.y)
            } else if (isZoomed()) {
                offY += v * 60f * density
                offX -= h * 60f * density
                clampPan(); invalidate()
            } else if (abs(v) > 0f) {
                onSwipe?.invoke(if (v < 0) 1 else -1)
            }
            return true
        }
        return super.onGenericMotionEvent(e)
    }

    private fun notePen(t: Long) {
        lastPenAt = t
        if (!penSeen) { penSeen = true; onPenSeen?.invoke() }
    }

    private fun isPenTool(tt: Int) = tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER

    private fun isMouse(e: MotionEvent, i: Int) = e.getToolType(i) == MotionEvent.TOOL_TYPE_MOUSE

    private fun findPen(e: MotionEvent): Int {
        for (i in 0 until e.pointerCount) if (isPenTool(e.getToolType(i))) return i
        return -1
    }

    /**
     * The S Pen side button. Android reports it as BUTTON_STYLUS_PRIMARY; some Samsung builds report it as
     * BUTTON_SECONDARY (the old "right click" mapping), so both count.
     */
    private fun buttonHeld(e: MotionEvent): Boolean =
        (e.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY or MotionEvent.BUTTON_SECONDARY)) != 0 &&
            e.getToolType(0) != MotionEvent.TOOL_TYPE_MOUSE

    // ---------------- strokes (pen, or a writing finger) ----------------

    private fun startStroke(e: MotionEvent, i: Int, isPen: Boolean) {
        // deliver pen samples the moment they arrive instead of once per frame
        if (Build.VERSION.SDK_INT >= 30) try { requestUnbufferedDispatch(e) } catch (_: Exception) {}
        parent?.requestDisallowInterceptTouchEvent(true)
        penStrokeId = e.getPointerId(i)
        liveIsPen = isPen
        live.clear(); liveTimes.clear(); predicted.clear()
        liveT0 = e.eventTime
        val x = e.getX(i)
        val y = e.getY(i)
        penDownX = x; penDownY = y; penDownT = e.eventTime; penTravel = 0f
        val button = isPen && buttonHeld(e)
        liveErasing = tool == Tool.ERASER || e.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER ||
            (button && penButton == PenButton.ERASE)
        liveLasso = !liveErasing && (tool == Tool.LASSO || (button && penButton == PenButton.SELECT))
        erasedThisGesture = false
        lastEraseX = Float.NaN; lastEraseY = Float.NaN
        liveAudio = recordingClock?.invoke()
        liveSnapped = false
        movingSelection = false
        // pen down inside a selection drags it
        val sel = selection
        if (sel != null && !liveErasing) {
            val px = toPageX(x)
            val py = toPageY(y)
            val pad = 16f / scale
            if (px in sel.left - pad..sel.right + pad && py in sel.top - pad..sel.bottom + pad) {
                movingSelection = true
                moveStartX = px; moveStartY = py; moveDx = 0f; moveDy = 0f
                return
            }
            if (!liveLasso) clearSelection()
        }
        if (liveLasso) clearSelection()
        addPoint(x, y, pressureOf(e, i), e.eventTime)
        armHold(x, y)
    }

    private fun pressureOf(e: MotionEvent, i: Int) = StrokeMath.normalizePressure(e.getPressure(i), liveIsPen && isPenTool(e.getToolType(i)))

    private fun pressureOf(e: MotionEvent, i: Int, h: Int) =
        StrokeMath.normalizePressure(e.getHistoricalPressure(i, h), liveIsPen && isPenTool(e.getToolType(i)))

    private fun continueStroke(e: MotionEvent) {
        val idx = e.findPointerIndex(penStrokeId)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (idx < 0) return
                // side button pressed mid-stroke: keep what was written, erase from here on (like Samsung Notes)
                if (liveIsPen && !liveErasing && !liveLasso && !movingSelection && penButton == PenButton.ERASE && buttonHeld(e)) {
                    removeCallbacks(holdCheck)
                    if (live.size >= 6) commitLive() else { live.clear(); liveTimes.clear() }
                    liveErasing = true
                }
                for (h in 0 until e.historySize) {
                    feed(e.getHistoricalX(idx, h), e.getHistoricalY(idx, h), pressureOf(e, idx, h), e.getHistoricalEventTime(h))
                }
                feed(e.getX(idx), e.getY(idx), pressureOf(e, idx), e.eventTime)
                updatePrediction()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = e.actionIndex
                if (e.getPointerId(i) != penStrokeId) return // a finger or palm lifting while the pen writes
                val canceled = Build.VERSION.SDK_INT >= 33 && (e.flags and MotionEvent.FLAG_CANCELED) != 0
                if (canceled) { cancelLive(); return }
                feed(e.getX(i), e.getY(i), pressureOf(e, i), e.eventTime)
                penUpT = e.eventTime
                penStrokeId = -1
                predicted.clear()
                // the hand is still on the glass: it isn't a finger gesture when the pen goes
                if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) fingersBlocked = true
                finishGesture()
            }
            MotionEvent.ACTION_CANCEL -> cancelLive()
        }
    }

    private fun feed(x: Float, y: Float, p: Float, t: Long) {
        penTravel = max(penTravel, hypot(x - penDownX, y - penDownY))
        if (movingSelection) {
            moveDx = toPageX(x) - moveStartX
            moveDy = toPageY(y) - moveStartY
            invalidateContent()
            return
        }
        addPoint(x, y, p, t)
        if (hypot(x - holdX, y - holdY) > 10f) armHold(x, y)
    }

    private fun addPoint(x: Float, y: Float, p: Float, t: Long) {
        val px = toPageX(x)
        val py = toPageY(y)
        if (liveErasing) {
            // a quick swipe moves far between samples: erase along the whole path, not just at each sample
            if (lastEraseX.isNaN()) eraseAt(px, py)
            else {
                val d = hypot(px - lastEraseX, py - lastEraseY)
                val n = (d / (ERASE_RADIUS * 0.5f)).toInt().coerceIn(1, 200)
                for (k in 1..n) eraseAt(lastEraseX + (px - lastEraseX) * k / n, lastEraseY + (py - lastEraseY) * k / n)
            }
            lastEraseX = px; lastEraseY = py
            hovering = true; hoverX = x; hoverY = y; hoverButton = tool != Tool.ERASER
            invalidate()
            return
        }
        if (liveSnapped) return
        val n = live.size
        if (n >= 3 && abs(live[n - 3] - px) < 0.3f && abs(live[n - 2] - py) < 0.3f) return
        live.add(px, py, p)
        liveTimes.add(t - liveT0)
        invalidate()
    }

    /** Ends the current stroke without saving it (a palm, or a gesture that turned out not to be writing). */
    private fun cancelLive() {
        removeCallbacks(holdCheck)
        if (liveErasing && erasedThisGesture) changed()
        if (movingSelection) { movingSelection = false; moveDx = 0f; moveDy = 0f; invalidateContent() }
        liveErasing = false
        liveLasso = false
        penStrokeId = -1
        live.clear(); liveTimes.clear(); predicted.clear()
        invalidate()
    }

    // ---------------- motion prediction ----------------

    private fun recordPrediction(e: MotionEvent) {
        try {
            val p = (predictor ?: androidx.input.motionprediction.MotionEventPredictor.newInstance(this).also { predictor = it })
                as androidx.input.motionprediction.MotionEventPredictor
            p.record(e)
        } catch (_: Throwable) { predictOn = false }
    }

    private fun updatePrediction() {
        predicted.clear()
        if (!predictOn || liveErasing || liveLasso || movingSelection || liveSnapped || !liveIsPen) return
        val p = predictor as? androidx.input.motionprediction.MotionEventPredictor ?: return
        val ev = try { p.predict() } catch (_: Throwable) { null } ?: return
        try {
            val idx = ev.findPointerIndex(penStrokeId).let { if (it < 0 && ev.pointerCount == 1) 0 else it }
            if (idx < 0) return
            val lastP = if (live.size >= 3) live[live.size - 1] else 0.5f
            for (h in 0 until ev.historySize) predicted.add(toPageX(ev.getHistoricalX(idx, h)), toPageY(ev.getHistoricalY(idx, h)), lastP)
            predicted.add(toPageX(ev.getX(idx)), toPageY(ev.getY(idx)), lastP)
            // never draw a long guess: it would look like a stray tail
            if (live.size >= 3) {
                val lx = live[live.size - 3]; val ly = live[live.size - 2]
                val far = hypot(predicted[predicted.size - 3] - lx, predicted[predicted.size - 2] - ly)
                if (far > 40f) predicted.clear()
            }
        } finally { ev.recycle() }
    }

    // ---------------- pen taps in Sync ▶ mode ----------------

    private var penTapId = -1

    private fun startPenTap(e: MotionEvent, i: Int) {
        penTapId = e.getPointerId(i)
        penDownX = e.getX(i); penDownY = e.getY(i); penDownT = e.eventTime
    }

    private fun continuePenTap(e: MotionEvent) {
        val act = e.actionMasked
        if (act == MotionEvent.ACTION_CANCEL) { penTapId = -1; return }
        if (act != MotionEvent.ACTION_UP && act != MotionEvent.ACTION_POINTER_UP) return
        val i = e.actionIndex
        if (e.getPointerId(i) != penTapId) return
        penTapId = -1
        if (act == MotionEvent.ACTION_POINTER_UP) fingersBlocked = true
        if (hypot(e.getX(i) - penDownX, e.getY(i) - penDownY) < 24f) tapAt(e.getX(i), e.getY(i))
    }

    // ---------------- fingers ----------------

    /** The rest of this touch (until every finger lifts) is ignored: a palm, or the hand holding the pen. */
    private var fingersBlocked = false
    private var fDownT = 0L
    private var fDownX = 0f
    private var fDownY = 0f
    private var fLastX = 0f
    private var fLastY = 0f
    private var fMaxPointers = 0
    private var fTravel = 0f
    private var fPanning = false
    private var fPinching = false
    private var pinchId1 = -1
    private var pinchId2 = -1
    private var pinchSpan = 0f
    private var pinchFx = 0f
    private var pinchFy = 0f
    private var pinchMoved = false

    private fun nearPen(t: Long) = (hovering && t - lastPenAt < 3000) || t - lastPenAt < PEN_GRACE_MS

    private fun isPalm(e: MotionEvent, i: Int): Boolean =
        max(e.getTouchMajor(i), e.getTouchMinor(i) * 1.4f) > palmPx

    private fun endFingers(cancel: Boolean) {
        if (penStrokeId != -1 && !liveIsPen) cancelLive()
        fPanning = false; fPinching = false
        pinchId1 = -1; pinchId2 = -1
        if (cancel) fingersBlocked = true
    }

    private fun handleFingers(e: MotionEvent) {
        val act = e.actionMasked
        val t = e.eventTime
        if (act == MotionEvent.ACTION_DOWN) {
            fingersBlocked = false
            fDownT = t; fDownX = e.x; fDownY = e.y; fLastX = e.x; fLastY = e.y
            fMaxPointers = 1; fTravel = 0f; fPanning = false; fPinching = false; pinchMoved = false
            if (nearPen(t) || isPalm(e, 0)) { fingersBlocked = true; return }
            parent?.requestDisallowInterceptTouchEvent(true)
            // "fingers can write": one finger draws until a second finger shows it's a gesture
            if (!stylusOnly && !penSeenRecently(t) && tool != Tool.PLAY) {
                startStroke(e, 0, isPen = false)
            }
            return
        }
        if (fingersBlocked) {
            if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) fingersBlocked = false
            return
        }
        when (act) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                if (isPalm(e, i) || nearPen(t)) { endFingers(cancel = true); return }
                fMaxPointers = max(fMaxPointers, e.pointerCount)
                if (e.pointerCount == 2) {
                    pinchId1 = e.getPointerId(0); pinchId2 = e.getPointerId(1)
                    pinchSpan = span(e); pinchFx = focusX(e); pinchFy = focusY(e)
                    fPinching = true; fPanning = false
                }
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until e.pointerCount) if (isPalm(e, i)) { endFingers(cancel = true); return }
                if (fPinching) {
                    val i1 = e.findPointerIndex(pinchId1)
                    val i2 = e.findPointerIndex(pinchId2)
                    if (i1 < 0 || i2 < 0) return
                    val s = hypot(e.getX(i1) - e.getX(i2), e.getY(i1) - e.getY(i2))
                    val fx = (e.getX(i1) + e.getX(i2)) / 2f
                    val fy = (e.getY(i1) + e.getY(i2)) / 2f
                    if (!pinchMoved && (abs(s - pinchSpan) > 18f * density || hypot(fx - pinchFx, fy - pinchFy) > 14f * density)) pinchMoved = true
                    if (pinchMoved && pinchSpan > 0f) {
                        offX += fx - pinchFx; offY += fy - pinchFy
                        zoomAround(scale * (s / pinchSpan), fx, fy)
                    }
                    pinchSpan = s; pinchFx = fx; pinchFy = fy
                    return
                }
                fTravel = max(fTravel, hypot(e.x - fDownX, e.y - fDownY))
                if (isZoomed() && (fPanning || fTravel > 14f * density)) {
                    fPanning = true
                    offX += e.x - fLastX; offY += e.y - fLastY
                    clampPan(); invalidate()
                }
                fLastX = e.x; fLastY = e.y
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (fPinching && e.getPointerId(e.actionIndex).let { it == pinchId1 || it == pinchId2 }) {
                    fPinching = false
                    // the remaining finger carries on as a pan, starting from where it is now
                    val rest = (0 until e.pointerCount).firstOrNull { it != e.actionIndex } ?: return
                    fLastX = e.getX(rest); fLastY = e.getY(rest)
                    fPanning = isZoomed()
                }
            }
            MotionEvent.ACTION_UP -> {
                val canceled = Build.VERSION.SDK_INT >= 33 && (e.flags and MotionEvent.FLAG_CANCELED) != 0
                val dt = t - fDownT
                val multi = fMaxPointers
                fPinching = false
                if (canceled) return
                if (multi >= 2) {
                    if (!pinchMoved && dt < 320) {
                        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        if (multi >= 3) onThreeFingerTap?.invoke() else onTwoFingerTap?.invoke()
                    }
                    return
                }
                if (fPanning) { fPanning = false; return }
                val dx = e.x - fDownX
                val dy = e.y - fDownY
                if (!isZoomed() && dt < 700 && abs(dx) > 110f * density.coerceAtMost(1.6f) && abs(dx) > abs(dy) * 1.8f) {
                    onSwipe?.invoke(if (dx < 0) 1 else -1)
                    return
                }
                if (hypot(dx, dy) < 12f * density) tapAt(e.x, e.y)
            }
            MotionEvent.ACTION_CANCEL -> endFingers(cancel = false)
        }
    }

    /** In "fingers can write" mode, a finger right after the pen is still the hand holding it. */
    private fun penSeenRecently(t: Long) = t - lastPenAt < 1500

    private fun span(e: MotionEvent) = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
    private fun focusX(e: MotionEvent) = (e.getX(0) + e.getX(1)) / 2f
    private fun focusY(e: MotionEvent) = (e.getY(0) + e.getY(1)) / 2f

    /** A tap (finger, or pen in Sync ▶ mode): Claude's notes, check boxes, and audio seeking. */
    private fun tapAt(x: Float, y: Float): Boolean {
        val px = toPageX(x)
        val py = toPageY(y)
        annotationAt(px, py)?.let { onAnnotationTap?.invoke(it); return true }
        if (tool != Tool.PLAY) {
            boxAt(px, py)?.let { toggleBox(it); return true }
            return false
        }
        val near = strokes.filter { it.recId != null && it.audioMs >= 0 }.minByOrNull { StrokeMath.distanceTo(it.pts, px, py) }
        if (near != null && StrokeMath.distanceTo(near.pts, px, py) < 40f) { onSeek?.invoke(near.recId!!, near.audioMs); return true }
        return false
    }

    private fun annotationAt(px: Float, py: Float): MarginNote? {
        val hit = annotationRects.entries.firstOrNull { it.value.contains(px, py) } ?: return null
        return annotations.firstOrNull { it.id == hit.key }
    }

    // ---- hold-to-snap shapes ----
    private var holdX = 0f
    private var holdY = 0f
    private var liveSnapped = false
    private val holdCheck = Runnable {
        if (!shapeSnap || liveSnapped || liveErasing || liveLasso || movingSelection || penStrokeId == -1 ||
            (tool != Tool.PEN && tool != Tool.MARKER) || live.size < 18) return@Runnable
        val shaped = ShapeSnap.snap(live.toArray()) ?: return@Runnable
        live.setAll(shaped)
        liveTimes.clear()
        for (i in 0 until shaped.size / 3) liveTimes.add(i * 8L)
        liveSnapped = true
        predicted.clear()
        confirmHaptic()
        invalidate()
    }

    private fun armHold(x: Float, y: Float) {
        holdX = x; holdY = y
        removeCallbacks(holdCheck)
        if (shapeSnap && !liveSnapped && !liveErasing && !liveLasso) postDelayed(holdCheck, 550)
    }

    private fun eraseAt(px: Float, py: Float) {
        val hit = strokes.filter { s -> StrokeMath.touches(s.pts, px, py, ERASE_RADIUS + s.width / 2f) }
        if (hit.isNotEmpty()) {
            if (!erasedThisGesture) { snapshot(); erasedThisGesture = true }
            strokes.removeAll(hit.toSet())
            invalidateContent()
        }
    }

    private fun finishGesture() {
        removeCallbacks(holdCheck)
        if (movingSelection) { finishMove(); return }
        if (liveErasing) {
            if (erasedThisGesture) changed()
            liveErasing = false
            hovering = false
            invalidate()
            return
        }
        if (liveLasso) {
            finishLasso()
            liveLasso = false
            return
        }
        if (live.size >= 3) {
            val arr = live.toArray()
            // a pen tap on one of Claude's notes opens it instead of leaving a dot
            if (penTravel < 10f && penUpT - penDownT < 350) {
                annotationAt(arr[0], arr[1])?.let { onAnnotationTap?.invoke(it); live.clear(); liveTimes.clear(); invalidate(); return }
            }
            // gestures first: tapping a check box, scribbling something out
            if (tool == Tool.PEN && !liveSnapped && handlePenGesture(arr)) {
                live.clear(); liveTimes.clear(); invalidate()
                return
            }
            commitLive()
        }
        live.clear(); liveTimes.clear()
        invalidate()
    }

    /** Saves the live ink as a stroke. */
    private fun commitLive() {
        if (live.size < 3) return
        snapshot()
        val audio = liveAudio
        val isMarker = tool == Tool.MARKER
        var s = Stroke(
            pts = live.toArray(),
            times = liveTimes.toLongArray(),
            t0 = System.currentTimeMillis(),
            width = if (isMarker) MARKER_WIDTH else penWidth,
            recId = audio?.first,
            audioMs = audio?.second ?: -1,
            color = if (isMarker) 0 else inkColor,
            marker = isMarker,
        )
        // a small square becomes a clean check box
        if (tool == Tool.PEN && checkboxInk) {
            val r = InkGestures.checkbox(s.pts)
            if (r != null && InkCommands.enclosedBy(s, strokes).isEmpty()) {
                val side = ((r.width() + r.height()) / 2f).coerceIn(24f, 56f)
                val sq = ShapeSnap.rect(r.centerX() - side / 2, r.centerY() - side / 2, r.centerX() + side / 2, r.centerY() + side / 2)
                s = s.copy(pts = sq, times = LongArray(sq.size / 3) { it * 8L }, box = true, width = max(penWidth, 3f))
                confirmHaptic()
            }
        }
        strokes.add(s)
        live.clear(); liveTimes.clear()
        invalidateContent()
        onStrokesChanged?.invoke(strokes.toList())
    }

    private fun finishMove() {
        val dx = moveDx
        val dy = moveDy
        movingSelection = false
        moveDx = 0f; moveDy = 0f
        if (abs(dx) < 1f && abs(dy) < 1f) {
            // a tap inside the selection: just leave it selected
            invalidateContent()
            return
        }
        snapshot()
        val ids = selectionIds
        for (i in strokes.indices) {
            val s = strokes[i]
            if (s.id in ids) strokes[i] = s.copy(pts = StrokeMath.translate(s.pts, dx, dy))
        }
        val b = boundsOf(strokes.filter { it.id in ids })
        selection = b
        changed()
        onSelectionMoved?.invoke(b)
        onLasso?.invoke(ids, b)
    }

    /** Pen gestures that act on existing ink instead of adding a stroke. True when the stroke was used up. */
    private fun handlePenGesture(arr: FloatArray): Boolean {
        var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        var i = 0
        while (i < arr.size) {
            minX = min(minX, arr[i]); maxX = max(maxX, arr[i]); minY = min(minY, arr[i + 1]); maxY = max(maxY, arr[i + 1])
            i += 3
        }
        // a tap on a check box ticks it
        if (maxX - minX < 8f && maxY - minY < 8f) {
            val hit = boxAt(arr[0], arr[1]) ?: return false
            toggleBox(hit)
            return true
        }
        if (!scribbleErase) return false
        val zone = InkGestures.scribble(arr) ?: return false
        val victims = strokes.filter { coveredBy(it, zone) }
        if (victims.isEmpty()) return false // nothing underneath: it's just a squiggle, keep it
        snapshot()
        strokes.removeAll(victims.toSet())
        clearSelection()
        confirmHaptic()
        changed()
        return true
    }

    /** Most of the stroke lies inside the scribbled area. */
    private fun coveredBy(s: Stroke, zone: RectF): Boolean {
        val n = s.pts.size / 3
        if (n == 0) return false
        var inside = 0
        var i = 0
        while (i < s.pts.size) {
            if (s.pts[i] >= zone.left - 12f && s.pts[i] <= zone.right + 12f &&
                s.pts[i + 1] >= zone.top - 12f && s.pts[i + 1] <= zone.bottom + 12f) inside++
            i += 3
        }
        return inside * 10 >= n * 6
    }

    private fun boxAt(px: Float, py: Float): Stroke? =
        strokes.lastOrNull { s ->
            if (!s.box) return@lastOrNull false
            val b = boundsOf(listOf(s))
            px >= b.left - 10f && px <= b.right + 10f && py >= b.top - 10f && py <= b.bottom + 10f
        }

    private fun toggleBox(box: Stroke) {
        val i = strokes.indexOfFirst { it.id == box.id }
        if (i < 0) return
        snapshot()
        strokes[i] = box.copy(checked = !box.checked)
        confirmHaptic()
        changed()
        onBoxToggle?.invoke(strokes[i])
    }

    private fun finishLasso() {
        if (live.size < 9) { live.clear(); liveTimes.clear(); invalidate(); return }
        val path = Path()
        path.moveTo(live[0], live[1])
        var i = 3
        while (i < live.size) { path.lineTo(live[i], live[i + 1]); i += 3 }
        path.close()
        val region = Region()
        region.setPath(path, Region(0, 0, PAGE_W.toInt() + 1, PAGE_H.toInt() + 1))
        val picked = strokes.filter { s ->
            val n = s.pts.size / 3
            var inside = 0
            var j = 0
            while (j < s.pts.size) { if (region.contains(s.pts[j].toInt(), s.pts[j + 1].toInt())) inside++; j += 3 }
            n > 0 && inside * 2 >= n
        }
        live.clear(); liveTimes.clear()
        if (picked.isEmpty()) { clearSelection(); return }
        val b = boundsOf(picked)
        selection = b
        selectionIds = picked.map { it.id }.toSet()
        invalidate()
        onLasso?.invoke(selectionIds, b)
    }

    private fun snapshot() {
        undoStack.addLast(strokes.toList())
        if (undoStack.size > 100) undoStack.removeFirst()
        redoStack.clear()
    }

    private fun changed() {
        invalidateContent()
        onStrokesChanged?.invoke(strokes.toList())
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(holdCheck)
        releaseNodes()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) (contentNode as RenderNode?)?.discardDisplayList()
        contentNode = null
        contentDirty = true
    }

    companion object {
        const val MARKER_WIDTH = 22f
        const val MAX_ZOOM = 5f
        /** Eraser reach around the pen tip, in page units. */
        const val ERASE_RADIUS = 12f
        /** Fingers this soon after the pen touched or hovered are the hand holding it. */
        const val PEN_GRACE_MS = 450L

        fun boundsOf(list: List<Stroke>): RectF {
            var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
            for (s in list) {
                var i = 0
                while (i < s.pts.size) {
                    l = min(l, s.pts[i]); r = max(r, s.pts[i])
                    t = min(t, s.pts[i + 1]); b = max(b, s.pts[i + 1])
                    i += 3
                }
            }
            return RectF(l, t, r, b)
        }
    }
}
