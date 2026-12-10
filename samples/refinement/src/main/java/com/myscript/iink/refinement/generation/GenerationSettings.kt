// Copyright @ MyScript. All rights reserved.

package com.myscript.iink.refinement.generation

import android.content.SharedPreferences
import androidx.core.content.edit
import com.myscript.iink.refinement.generation.GenerationSettings.Companion.PROP_REFINEMENT_STRENGTH
import com.myscript.iink.refinement.generation.GenerationSettings.Companion.PROP_STYLIZATION_STRENGTH

/**
 * How strongly the handwriting generator reworks the input ink during a refinement.
 *
 * [LOW] stays closest to the user's strokes and is the fastest, [HIGH] moves furthest towards a
 * fully generated result and costs the most CPU and time, [MEDIUM] balances the two.
 */
enum class RefinementStrength(val value: String, val label: String) {
    LOW("low", "Low"),
    MEDIUM("medium", "Medium"),
    HIGH("high", "High");

    companion object {
        fun fromOrdinal(ordinal: Int): RefinementStrength =
                entries.getOrElse(ordinal) { GenerationSettings.DEFAULT_REFINEMENT_STRENGTH }
    }
}

/**
 * When the strokes written by the user are refined.
 *
 * [SINGLE_LINE] refines the previous line as soon as the pen is put down on a new one (or once the pen
 * stays up for a while), without interrupting the user. [PEN_UP] refines everything written so far
 * shortly after each pen up, and putting the pen down again cancels the refinement in progress.
 */
enum class RefinementMode(val value: String, val label: String) {
    SINGLE_LINE("single-line", "Single line"),
    PEN_UP("pen-up", "Pen up"),
}

/**
 * Persisted handwriting generation parameters, exposed by the settings panel.
 *
 * Values are stored as they are displayed (the SeekBar step for the stylization strength) so that
 * saving and restoring is idempotent, and converted to the range expected by iink on read.
 *
 * All of them are `handwriting-generation.session.*` parameters: they are read at each refinement,
 * so changing them never requires recreating the generator.
 */
class GenerationSettings(private val preferences: SharedPreferences) {

    /** Step in `0..STYLIZATION_STRENGTH_STEP_COUNT`, as exposed by the settings panel SeekBar. */
    var stylizationStrengthStep: Int
        get() = preferences.getInt(KEY_STYLIZATION_STRENGTH, DEFAULT_STYLIZATION_STRENGTH_STEP)
                .coerceIn(0, STYLIZATION_STRENGTH_STEP_COUNT)
        set(value) = preferences.edit {
            putInt(KEY_STYLIZATION_STRENGTH, value.coerceIn(0, STYLIZATION_STRENGTH_STEP_COUNT))
        }

    /** Value for [PROP_STYLIZATION_STRENGTH], in `0.0..1.0`. */
    val stylizationStrength: Double
        get() = stylizationStrengthStep / STYLIZATION_STRENGTH_STEP_COUNT.toDouble()

    /** Value for [PROP_REFINEMENT_STRENGTH]. */
    var refinementStrength: RefinementStrength
        get() = preferences.getString(KEY_REFINEMENT_STRENGTH, null)
                ?.let { stored -> RefinementStrength.entries.firstOrNull { it.value == stored } }
                ?: DEFAULT_REFINEMENT_STRENGTH
        set(value) = preferences.edit { putString(KEY_REFINEMENT_STRENGTH, value.value) }

    /** When refinements are triggered; an app-side setting, not an iink parameter. */
    var refinementMode: RefinementMode
        get() = preferences.getString(KEY_REFINEMENT_MODE, null)
                ?.let { stored -> RefinementMode.entries.firstOrNull { it.value == stored } }
                ?: DEFAULT_REFINEMENT_MODE
        set(value) = preferences.edit { putString(KEY_REFINEMENT_MODE, value.value) }

    companion object {
        const val PREFERENCES_NAME = "generation-settings"

        const val PROP_STYLIZATION_STRENGTH = "handwriting-generation.session.stylization-strength"
        const val PROP_REFINEMENT_STRENGTH = "handwriting-generation.session.refinement-strength"

        // The stylization strength property expects a value in 0..1, the SeekBar exposes integer steps.
        const val STYLIZATION_STRENGTH_STEP_COUNT = 10

        val DEFAULT_REFINEMENT_STRENGTH = RefinementStrength.MEDIUM
        val DEFAULT_REFINEMENT_MODE = RefinementMode.SINGLE_LINE
        private const val DEFAULT_STYLIZATION_STRENGTH_STEP = 0

        private const val KEY_STYLIZATION_STRENGTH = "stylization-strength-step"
        private const val KEY_REFINEMENT_STRENGTH = "refinement-strength"
        private const val KEY_REFINEMENT_MODE = "refinement-mode"
    }
}
