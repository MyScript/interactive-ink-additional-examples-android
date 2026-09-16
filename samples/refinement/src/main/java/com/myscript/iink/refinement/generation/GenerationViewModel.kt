// Copyright @ MyScript. All rights reserved.

package com.myscript.iink.refinement.generation

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.myscript.iink.Engine
import com.myscript.iink.HandwritingGenerator
import com.myscript.iink.MimeType
import com.myscript.iink.PointerEvent
import com.myscript.iink.refinement.InkApplication
import com.myscript.iink.graphics.Transform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class GenerationProfile(
    val index: Int = -1,
    val profilePath: String? = null) {

    fun isValid() = index > -1 || profilePath != null

    companion object {
        fun fromPath(path: String): GenerationProfile {
            return GenerationProfile(profilePath = path)
        }
    }
}

class GenerationViewModel(
    application: Application,
    private val engine: Engine,
    val settings: GenerationSettings
) : AndroidViewModel(application) {

    // Guards the generator reference itself and not only its content: the generator is recreated
    // whenever a `handwriting-generation.init.*` setting changes, so synchronizing on the instance
    // would not serialize a generation against such a swap.
    private val generatorLock = Any()

    private var generator: HandwritingGenerator? = null

    private var appliedBootstrapStepCount = -1

    /** Whether the persisted bootstrap amount no longer matches the one the generator was created with. */
    val isBootstrapStepCountStale: Boolean
        get() = settings.bootstrapStepCount != appliedBootstrapStepCount

    init {
        engine.configuration.setString("handwriting-generation.init.resource","mul_Latn-hw-gen.res")
        synchronized(generatorLock) {
            createGenerator(settings.bootstrapStepCount)
        }
    }

    // Must be called while holding `generatorLock`.
    // Note that the engine configuration is shared: it is owned by the application, not by this ViewModel.
    private fun createGenerator(bootstrapStepCount: Int) {
        engine.configuration.setNumber(GenerationSettings.PROP_BOOTSTRAP_STEP_COUNT, bootstrapStepCount)
        generator = engine.createHandwritingGenerator()
        appliedBootstrapStepCount = bootstrapStepCount
    }

    /**
     * Applies the persisted bootstrap amount, recreating the generator when needed: iink only reads
     * `handwriting-generation.init.*` properties when the generator is created.
     *
     * Does nothing when the value did not change, and never runs on the calling thread so that a
     * generation in progress cannot block the UI.
     */
    fun applyBootstrapStepCount() {
        val bootstrapStepCount = settings.bootstrapStepCount
        if (bootstrapStepCount == appliedBootstrapStepCount) return

        // Outside of the lock, so that a generation waiting for the generator releases it promptly.
        cancelGeneration()

        viewModelScope.launch(Dispatchers.Default) {
            synchronized(generatorLock) {
                if (bootstrapStepCount == appliedBootstrapStepCount) return@synchronized
                generator?.close()
                generator = null
                createGenerator(bootstrapStepCount)
            }
        }
    }

    private fun cancelGeneration() {
        val generator = generator ?: return
        if (generator.isClosed) return
        // The `isClosed` check is not atomic with regards to a concurrent close.
        runCatching { generator.cancel() }
    }

    fun buildProfile(iinkFile: File): GenerationProfile{
        if (!iinkFile.exists()) return GenerationProfile()

        return synchronized(generatorLock) {
            val generator = generator ?: return GenerationProfile()

            val builder = generator.createHandwritingProfileBuilder()
            val profile = try {
                builder.createFromFile(iinkFile.absolutePath)
            } catch (_: IllegalArgumentException) {
                return GenerationProfile()
            }

            val profileDirectory = File(getApplication<Application>().filesDir, "profiles")
            if (!profileDirectory.exists()) profileDirectory.mkdirs()

            val profileFile = File(profileDirectory, "latest.profile")
            profileFile.delete()

            builder.store(profile, profileFile.absolutePath)
            GenerationProfile.fromPath(profileFile.absolutePath)
        }
    }

    suspend fun generate(jiix: String, profile: GenerationProfile): List<PointerEvent> {
        if (jiix.isEmpty()) return emptyList()

        return withContext(Dispatchers.Default) {
            synchronized(generatorLock) {
                val generator = generator ?: return@synchronized emptyList()

                val builder = generator.createHandwritingProfileBuilder()
                val handwritingProfile = if (profile.profilePath != null && File(profile.profilePath).exists()) {
                    builder.load(profile.profilePath)
                } else {
                    builder.getPredefinedProfileAt(0)
                }

                val sessionParameters = engine.createParameterSet().apply {
                    setBoolean(GenerationSettings.PROP_ENABLE_INK_BOOTSTRAP, settings.enableInkBootstrap)
                    setNumber(GenerationSettings.PROP_FIDELITY_VS_READABILITY, settings.fidelityVsReadability)
                }

                generator.start("Text", handwritingProfile, sessionParameters)

                generator.add(jiix, MimeType.JIIX)

                generator.end()
                generator.waitForIdle()

                val result = generator.getResult()
                val events = result.toPointerEvents(Transform())

                events.toList()
            }
        }
    }

    override fun onCleared() {
        // Before locking: this runs on the main thread.
        cancelGeneration()
        synchronized(generatorLock) {
            generator?.close()
            generator = null
        }
        super.onCleared()
    }
}

class GenerationViewModelFactory(private val application: Application) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return when {
            modelClass.isAssignableFrom(GenerationViewModel::class.java) -> {
                val engine = checkNotNull((application as InkApplication).engine)
                val preferences = application.getSharedPreferences(
                        GenerationSettings.PREFERENCES_NAME, Context.MODE_PRIVATE)
                GenerationViewModel(application, engine, GenerationSettings(preferences)) as T
            }
            else -> throw IllegalArgumentException("Unknown ViewModel $modelClass")
        }
    }
}
