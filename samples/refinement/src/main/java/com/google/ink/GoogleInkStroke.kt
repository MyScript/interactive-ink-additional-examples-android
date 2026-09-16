// Copyright @ MyScript. All rights reserved.

package com.google.ink

import android.util.DisplayMetrics
import androidx.ink.brush.InputToolType
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import com.myscript.iink.PointerEvent
import com.myscript.iink.PointerEventType
import com.myscript.iink.PointerType
import com.myscript.iink.refinement.util.DisplayMetricsConverter
import java.util.UUID

class GoogleInkStroke(
    val id: String = UUID.randomUUID().toString(),
    val start: Long = System.currentTimeMillis(),
    val stroke: Stroke,
    /** Whether this stroke is the result of a handwriting refinement. Persisted along with the stroke. */
    val refined: Boolean = false) {

    fun toPointerEvents(): List<PointerEvent> {
        val pointerEvents = mutableListOf<PointerEvent>()
        for (index in 0 until stroke.inputs.size) {
            val point = stroke.inputs[index]
            val pointerEventType = when (index) {
                0 -> PointerEventType.DOWN
                stroke.inputs.size - 1 -> PointerEventType.UP
                else -> PointerEventType.MOVE
            }

            pointerEvents.add(PointerEvent(pointerEventType, point.x, point.y, start + point.elapsedTimeMillis, 0f, PointerType.PEN, 0))
        }

        // A stroke made of a single input only yields a DOWN event, which would leave the pointer down
        // and make the next stroke fail. iink expects each stroke to be closed, so duplicate the last
        // event as the missing UP.
        val lastEvent = pointerEvents.lastOrNull()
        if (lastEvent != null && lastEvent.eventType != PointerEventType.UP) {
            pointerEvents.add(PointerEvent(lastEvent).apply { eventType = PointerEventType.UP })
        }

        return pointerEvents
    }

    companion object {
        fun fromPointerEvents(pointerEvents: List<PointerEvent>, displayMetrics: DisplayMetrics, refined: Boolean = false, convertToPx: Boolean = true): GoogleInkStroke {
            val initialTime = pointerEvents.firstOrNull()?.t ?: 0L

            val strokeInputBatch = MutableStrokeInputBatch()
            val converter = DisplayMetricsConverter(displayMetrics)

            var prevElapsedTimeMillis = -1L
            pointerEvents.forEach {
                val elapsedTimeMillis = it.t - initialTime
                if (elapsedTimeMillis > prevElapsedTimeMillis) {
                    strokeInputBatch.add(InputToolType.STYLUS, if (convertToPx) converter.x_mm2px(it.x) else it.x, if (convertToPx) converter.y_mm2px(it.y) else it.y, elapsedTimeMillis)
                }
                prevElapsedTimeMillis = elapsedTimeMillis
            }

            return GoogleInkStroke(start = initialTime, stroke = Stroke(GoogleInkStrokeView.brushFor(refined), strokeInputBatch), refined = refined)
        }
    }
}