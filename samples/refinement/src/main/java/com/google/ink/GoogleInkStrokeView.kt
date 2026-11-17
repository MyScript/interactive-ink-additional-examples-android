package com.google.ink

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.brush.Brush
import androidx.ink.brush.StockBrushes
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import androidx.ink.strokes.Stroke
import androidx.input.motionprediction.MotionEventPredictor
import com.google.ink.GoogleInkStrokeView.Companion.REFINED_BRUSH
import com.myscript.iink.refinement.R

class CanvasView : View {
    constructor(context: Context) : super(context)
    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs)
    constructor(context: Context, attrs: AttributeSet?, defStyleAttr: Int) : super(context, attrs, defStyleAttr)

    interface DrawingListener {
        fun onDraw(canvas: Canvas)
    }

    var drawingListener: DrawingListener? = null

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        drawingListener?.onDraw(canvas)
    }
}

class GoogleInkStrokeView : FrameLayout {

    interface StrokesListener {
        fun onStrokeAdded(stroke: GoogleInkStroke)
    }

    private var currentPointerId = 0
    private var currentStrokeId: InProgressStrokeId? = null
    private val brush = DEFAULT_BRUSH

    var strokesListener : StrokesListener? = null

    private lateinit var motionEventPredictor: MotionEventPredictor

    private val strokes = mutableListOf<GoogleInkStroke>()
    private val fadingOutStrokes = mutableListOf<GoogleInkStroke>()
    private val strokeAlphas = mutableMapOf<String, Float>()
    private var pendingAnimatedIds: Set<String> = emptySet()

    // A pair of (old stroke fading out, new stroke fading in) driven by a single animator.
    private data class MorphPair(
        val oldStroke: GoogleInkStroke,
        val newStroke: GoogleInkStroke,
        var progress: Float = 0f,
    )
    private val morphingPairs = mutableListOf<MorphPair>()
    // IDs of new strokes currently being morphed in — skip them in the normal stroke list render
    // so they are only drawn through their MorphPair entry.
    private val morphingNewStrokeIds = mutableSetOf<String>()

    fun setPendingAnimatedIds(ids: Set<String>) {
        pendingAnimatedIds = ids
    }
    private val canvasStrokeRenderer = CanvasStrokeRenderer.create()
    private val canvasTransform = Matrix()

    private val canvas: CanvasView
        get() = findViewById(R.id.canvas)

    constructor(context: Context) : super(context) {
        init()
    }
    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs) {
        init()
    }
    constructor(context: Context, attrs: AttributeSet?, defStyleAttr: Int) : super(context, attrs, defStyleAttr) {
        init()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun init() {
        inflate(context, R.layout.view_stroke, this)

        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )

        canvas.drawingListener = object : CanvasView.DrawingListener {
            override fun onDraw(canvas: Canvas) {
                // Draw morphing pairs first: old stroke fades out while new one fades in.
                for (pair in morphingPairs) {
                    val oldAlpha = ((1f - pair.progress) * 255).toInt().coerceIn(0, 255)
                    val newAlpha = (pair.progress * 255).toInt().coerceIn(0, 255)

                    val oldSave = canvas.saveLayerAlpha(
                        0f, 0f,
                        this@GoogleInkStrokeView.width.toFloat(),
                        this@GoogleInkStrokeView.height.toFloat(),
                        oldAlpha
                    )
                    canvasStrokeRenderer.draw(canvas, pair.oldStroke.stroke, canvasTransform)
                    canvas.restoreToCount(oldSave)

                    val newSave = canvas.saveLayerAlpha(
                        0f, 0f,
                        this@GoogleInkStrokeView.width.toFloat(),
                        this@GoogleInkStrokeView.height.toFloat(),
                        newAlpha
                    )
                    canvasStrokeRenderer.draw(canvas, pair.newStroke.stroke, canvasTransform)
                    canvas.restoreToCount(newSave)
                }

                // Draw regular strokes, skipping any that are already handled by a MorphPair.
                for (stroke in strokes + fadingOutStrokes) {
                    if (stroke.id in morphingNewStrokeIds) continue
                    val alpha = strokeAlphas[stroke.id]
                    if (alpha != null) {
                        val intAlpha = (alpha * 255).toInt().coerceIn(0, 255)
                        val saveCount = canvas.saveLayerAlpha(
                            0f, 0f,
                            this@GoogleInkStrokeView.width.toFloat(),
                            this@GoogleInkStrokeView.height.toFloat(),
                            intAlpha
                        )
                        canvasStrokeRenderer.draw(canvas, stroke.stroke, canvasTransform)
                        canvas.restoreToCount(saveCount)
                    } else {
                        canvasStrokeRenderer.draw(canvas, stroke.stroke, canvasTransform)
                    }
                }
            }
        }

        val strokeView = findViewById<InProgressStrokesView>(R.id.strokeview)

        motionEventPredictor = MotionEventPredictor.newInstance(strokeView)

        strokeView.apply {
            addFinishedStrokesListener(object : InProgressStrokesFinishedListener {
                override fun onStrokesFinished(strokes: Map<InProgressStrokeId, Stroke>) {
                    val googleInStrokes = strokes.values.map { stroke ->  GoogleInkStroke(stroke = stroke) }
                    this@GoogleInkStrokeView.strokes.addAll(googleInStrokes)
                    canvas.invalidate()

                    removeFinishedStrokes(strokes.keys)

                    googleInStrokes.forEach { googleInkStroke ->
                        strokesListener?.onStrokeAdded(googleInkStroke)
                    }
                }
            })

            setOnTouchListener { view, event -> handleTouchEvent(view, event) }
        }
    }

    private fun handleTouchEvent(view: View, event: MotionEvent): Boolean {
        require(view is InProgressStrokesView)

        motionEventPredictor.record(event)
        val predictedEvent = motionEventPredictor.predict()

        val result = when (event.actionMasked) {
            // A pointer goes down, either as the first one or while others already are: only an
            // active pen may write, and only one stroke is drawn at a time, so a pen can start
            // writing even when a palm is already resting on the canvas.
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val pointerIndex = event.actionIndex
                if (currentStrokeId == null && event.isActivePen(pointerIndex)) {
                    view.requestUnbufferedDispatch(event)
                    val pointerId = event.getPointerId(pointerIndex)
                    currentPointerId = pointerId
                    currentStrokeId = view.startStroke(event = event, pointerId = pointerId, brush = brush)
                }
                true
            }

            MotionEvent.ACTION_MOVE -> {
                val strokeId = currentStrokeId
                if (strokeId != null) {
                    for (pointerIndex in 0 until event.pointerCount) {
                        if (event.getPointerId(pointerIndex) != currentPointerId) continue
                        view.addToStroke(event, currentPointerId, strokeId, predictedEvent)
                    }
                }
                true
            }

            // The tracked pointer lifted while other fingers are still down.
            MotionEvent.ACTION_POINTER_UP -> {
                val pointerId = event.getPointerId(event.actionIndex)
                if (pointerId == currentPointerId) {
                    val strokeId = currentStrokeId
                    if (strokeId != null) {
                        view.finishStroke(event, pointerId, strokeId)
                        currentStrokeId = null
                    }
                }
                true
            }

            MotionEvent.ACTION_UP -> {
                val pointerId = event.getPointerId(event.actionIndex)
                val strokeId = currentStrokeId
                if (pointerId == currentPointerId && strokeId != null) {
                    view.finishStroke(event, pointerId, strokeId)
                    currentStrokeId = null
                    view.performClick()
                }
                true
            }

            MotionEvent.ACTION_CANCEL -> {
                val strokeId = currentStrokeId
                if (strokeId != null) {
                    view.cancelStroke(strokeId, event)
                    currentStrokeId = null
                }
                true
            }

            else -> false
        }

        predictedEvent?.recycle()
        return result
    }

    /**
     * Whether the pointer at [pointerIndex] is an active pen. A finger, a palm or a passive stylus
     * is reported as [MotionEvent.TOOL_TYPE_FINGER] and must not write on the canvas.
     */
    private fun MotionEvent.isActivePen(pointerIndex: Int): Boolean =
            getToolType(pointerIndex) == MotionEvent.TOOL_TYPE_STYLUS

    fun drawStrokes(newStrokes: List<GoogleInkStroke>) {
        val animatedIds = pendingAnimatedIds
        pendingAnimatedIds = emptySet()
        drawStrokes(newStrokes, animatedIds)
    }

    private fun drawStrokes(newStrokes: List<GoogleInkStroke>, animatedIds: Set<String>) {
        val oldIds = strokes.map { it.id }.toSet()
        val newIds = newStrokes.map { it.id }.toSet()

        val removed = if (animatedIds.isNotEmpty()) strokes.filter { it.id !in newIds } else emptyList()
        val added = newStrokes.filter { it.id !in oldIds && it.id in animatedIds }

        strokes.clear()
        strokes.addAll(newStrokes)

        // Pair up removed and added strokes for a crossfade morph: the old stroke fades out
        // while its paired new stroke fades in, driven by a single animator so they stay in sync.
        val morphCount = minOf(removed.size, added.size)
        for (i in 0 until morphCount) {
            val pair = MorphPair(oldStroke = removed[i], newStroke = added[i])
            morphingPairs.add(pair)
            morphingNewStrokeIds.add(added[i].id)

            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ANIMATION_DURATION_MS
                addUpdateListener { animator ->
                    pair.progress = animator.animatedValue as Float
                    canvas.invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        morphingPairs.remove(pair)
                        morphingNewStrokeIds.remove(added[i].id)
                        canvas.invalidate()
                    }
                })
                start()
            }
        }

        canvas.invalidate()
    }

    companion object {
        val DEFAULT_BRUSH = Brush.createWithColorIntArgb(family = StockBrushes.marker(), colorIntArgb = Color.BLACK, size = 6f, epsilon = 0.1F)
        val REFINED_BRUSH = Brush.createWithColorIntArgb(family = StockBrushes.marker(), colorIntArgb = Color.BLACK, size = 6f, epsilon = 0.1F)

        /**
         * The brush always follows the refinement flag. Both brushes are black: give [REFINED_BRUSH]
         * another color to tell refined strokes apart while debugging.
         */
        fun brushFor(refined: Boolean): Brush = if (refined) REFINED_BRUSH else DEFAULT_BRUSH
        private const val ANIMATION_DURATION_MS = 500L
    }
}
