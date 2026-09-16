// Copyright @ MyScript. All rights reserved.

package com.myscript.iink.refinement.generation

import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Persisted handwriting generation parameters, exposed by the settings panel.
 *
 * Values are stored as they are displayed (the SeekBar step for the fidelity vs readability ratio)
 * so that saving and restoring is idempotent, and converted to the range expected by iink on read.
 */
class GenerationSettings(private val preferences: SharedPreferences) {

    /** Step in `0..FIDELITY_READABILITY_STEP_COUNT`, as exposed by the settings panel SeekBar. */
    var fidelityVsReadabilityStep: Int
        get() = preferences.getInt(KEY_FIDELITY_VS_READABILITY, DEFAULT_FIDELITY_VS_READABILITY_STEP)
                .coerceIn(0, FIDELITY_READABILITY_STEP_COUNT)
        set(value) = preferences.edit {
            putInt(KEY_FIDELITY_VS_READABILITY, value.coerceIn(0, FIDELITY_READABILITY_STEP_COUNT))
        }

    /** Value for [PROP_FIDELITY_VS_READABILITY], in `0.0..1.0`. */
    val fidelityVsReadability: Double
        get() = fidelityVsReadabilityStep / FIDELITY_READABILITY_STEP_COUNT.toDouble()

    /** Value for [PROP_ENABLE_INK_BOOTSTRAP]. */
    var enableInkBootstrap: Boolean
        get() = preferences.getBoolean(KEY_ENABLE_INK_BOOTSTRAP, DEFAULT_ENABLE_INK_BOOTSTRAP)
        set(value) = preferences.edit { putBoolean(KEY_ENABLE_INK_BOOTSTRAP, value) }

    /** Value for [PROP_BOOTSTRAP_STEP_COUNT], in `0..BOOTSTRAP_STEP_COUNT_MAX`. */
    var bootstrapStepCount: Int
        get() = preferences.getInt(KEY_BOOTSTRAP_STEP_COUNT, DEFAULT_BOOTSTRAP_STEP_COUNT)
                .coerceIn(0, BOOTSTRAP_STEP_COUNT_MAX)
        set(value) = preferences.edit {
            putInt(KEY_BOOTSTRAP_STEP_COUNT, value.coerceIn(0, BOOTSTRAP_STEP_COUNT_MAX))
        }

    companion object {
        const val PREFERENCES_NAME = "generation-settings"

        const val PROP_ENABLE_INK_BOOTSTRAP = "handwriting-generation.session.enable-ink-bootstrap"
        const val PROP_FIDELITY_VS_READABILITY = "handwriting-generation.session.fidelity-vs-readability"
        const val PROP_BOOTSTRAP_STEP_COUNT = "handwriting-generation.init.bootstrap-step-count"

        // The fidelity vs readability property expects a value in 0..1, the SeekBar exposes integer steps.
        const val FIDELITY_READABILITY_STEP_COUNT = 10
        const val BOOTSTRAP_STEP_COUNT_MAX = 12

        private const val DEFAULT_FIDELITY_VS_READABILITY_STEP = 0
        private const val DEFAULT_ENABLE_INK_BOOTSTRAP = false
        private const val DEFAULT_BOOTSTRAP_STEP_COUNT = 2

        private const val KEY_FIDELITY_VS_READABILITY = "fidelity-vs-readability-step"
        private const val KEY_ENABLE_INK_BOOTSTRAP = "enable-ink-bootstrap"
        private const val KEY_BOOTSTRAP_STEP_COUNT = "bootstrap-step-count"
    }
}
