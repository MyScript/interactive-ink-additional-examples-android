// Copyright @ MyScript. All rights reserved.

package com.myscript.iink.refinement.ink.serialization

import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import com.google.gson.Gson
import com.google.ink.GoogleInkStroke
import com.google.ink.GoogleInkStrokeView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun List<GoogleInkStroke>.json(): String {
    val inkFormats = mapNotNull { googleInkStroke ->
        val X = mutableListOf<Float>()
        val Y = mutableListOf<Float>()
        val deltas = mutableListOf<Long>()
        val F = mutableListOf<Float>()

        for (index in 0 until googleInkStroke.stroke.inputs.size) {
            X.add(googleInkStroke.stroke.inputs[index].x)
            Y.add(googleInkStroke.stroke.inputs[index].y)
            deltas.add(googleInkStroke.stroke.inputs[index].elapsedTimeMillis)
            F.add(0f)
        }

        InkFormat(
            timestamp = formatTimestamp(googleInkStroke.start),
            X = X,
            Y = Y,
            T = deltas,
            F = F,
            type = "stroke",
            id = googleInkStroke.id,
            refined = googleInkStroke.refined
        )
    }

    val inkRoot = InkRoot(
        version = "4",
        type = "Drawing",
        id = "MainBlock",
        items = inkFormats
    )

    return Gson().toJson(inkRoot)
}

fun parseJson(json: String): List<GoogleInkStroke> {
    val inkRoot = Gson().fromJson(json, InkRoot::class.java)
    return inkRoot.items.map { item ->
        val initialTimestamp = stringToTimestamp(item.timestamp)

        val strokeInputBatch = MutableStrokeInputBatch()
        item.X.forEachIndexed { index, x ->
            // On the previous renderer, the first point of each stroke was duplicated, so we need to ignore it in order to be backward compatible in this sample, because Google Ink does not allowed for duplicated points.
            if (index >= 1
                && item.X[index] == item.X[index-1]
                && item.Y[index] == item.Y[index-1]
                && item.T[index] == item.T[index-1])
                return@forEachIndexed

            strokeInputBatch.add(StrokeInput.create(x, item.Y[index],    item.T[index], pressure = item.F[index]))
        }

        GoogleInkStroke(id = item.id, start = initialTimestamp, stroke = Stroke(GoogleInkStrokeView.brushFor(item.refined), strokeInputBatch.toImmutable()), refined = item.refined)
    }
}

private const val DATE_FORMAT = "yyyy-MM-dd HH:mm:ss.SSS"
private val simpleDateFormat = SimpleDateFormat(DATE_FORMAT, Locale.US)

fun formatTimestamp(timestamp: Long): String {
    val date = Date(timestamp)
    return simpleDateFormat.format(date)
}

fun stringToTimestamp(dateString: String): Long {
    val date = simpleDateFormat.parse(dateString)
    return date?.time ?: 0L
}