/*
 * Copyright (c) MyScript. All rights reserved.
 */
package com.myscript.iink.samples.recognizer

import com.google.gson.annotations.SerializedName
import com.myscript.iink.PointerType

/**
 * One ink stroke, as stored in the pointerEvents.json files (same format as the batch-mode sample).
 * Coordinates are expressed in millimeters, timestamps in milliseconds.
 * Optional fields are nullable so that hand-made input files load gracefully.
 */
data class Stroke(
    val pointerType: PointerType? = PointerType.PEN,
    val pointerId: Int = 0,
    // Gson does not apply Kotlin defaults nor null-safety: every field may be missing in the file
    private val x: FloatArray? = null,
    private val y: FloatArray? = null,
    private val t: LongArray? = null,
    private val p: FloatArray? = null
) {
    val size: Int get() = minOf(x?.size ?: 0, y?.size ?: 0)

    fun x(index: Int): Float = x!![index]

    fun y(index: Int): Float = y!![index]

    fun timestamp(index: Int): Long = t?.getOrNull(index) ?: (index * 10L)

    fun pressure(index: Int): Float = p?.getOrNull(index) ?: 1.0f
}

class PointerEventsFile {
    @SerializedName("events")
    val strokes: List<Stroke>? = null
}
