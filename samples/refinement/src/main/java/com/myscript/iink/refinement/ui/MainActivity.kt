// Copyright @ MyScript. All rights reserved.

package com.myscript.iink.refinement.ui

import android.annotation.SuppressLint
import android.graphics.RectF
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.webkit.WebSettings
import android.webkit.WebViewClient
import android.widget.SeekBar
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.lifecycle.lifecycleScope
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.ink.GoogleInkStroke
import com.google.ink.GoogleInkStrokeView
import com.myscript.iink.MimeType
import com.myscript.iink.refinement.R
import com.myscript.iink.refinement.databinding.DialogGenerationSettingsBinding
import com.myscript.iink.refinement.databinding.MainActivityBinding
import com.myscript.iink.refinement.generation.GenerationProfile
import com.myscript.iink.refinement.generation.GenerationSettings
import com.myscript.iink.refinement.generation.GenerationViewModel
import com.myscript.iink.refinement.generation.GenerationViewModelFactory
import com.myscript.iink.refinement.generation.RefinementMode
import com.myscript.iink.refinement.generation.RefinementStrength
import com.myscript.iink.refinement.ui.MainActivity.Companion.IDLE_REFINEMENT_DELAY_MS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val binding by lazy { MainActivityBinding.inflate(layoutInflater) }

    private val inkViewModel: InkViewModel by viewModels { InkViewModel.Factory }

    private val generationViewModel: GenerationViewModel by viewModels {
        GenerationViewModelFactory(application)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right , systemBars.bottom)
            insets
        }

        binding.iinkModelPreview.apply {
            webViewClient = WebViewClient()
            settings.apply {
                javaScriptEnabled = true
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
        }

        // In the Microsoft surface Duo sample (which serves as basis for this demo), the code in InkView may require some time to prepare after a rotation.
        // If we do not account for this delay, the ViewModel may transmit the strokes prematurely,
        // at a time when the canvas is not yet available.
        binding.inkView.doOnLayout {
            // Be aware that calling drawStrokes in this context may not be optimal for performance,
            // as it triggers a complete redraw with each LiveData update.
            // While this method serves as a quick demonstration of how strokes are drawn, your application should be designed to handle this more efficiently
            inkViewModel.strokes.observe(this, binding.inkView::drawStrokes)
        }
        inkViewModel.recognitionFeedback.observe(this, ::onRecognitionUpdate)
        inkViewModel.iinkModel.observe(this, ::onIInkModelUpdate)
        inkViewModel.editorHistoryState.observe(this, ::onUndoRedoStateUpdate)
    }

    override fun onStart() {
        super.onStart()

        with(binding) {
            inkView.strokesListener = StrokesListener()
            undoBtn.setOnClickListener {
                cancelRefinement()
                inkViewModel.undo()
            }
            redoBtn.setOnClickListener {
                cancelRefinement()
                inkViewModel.redo()
            }
            clearInkBtn.setOnClickListener {
                cancelRefinement()
                inkViewModel.clearInk()
            }
            clearProfileBtn.setOnClickListener {
                cancelRefinement()
                lastProfile = GenerationProfile()
            }

            recognitionSwitch.setOnCheckedChangeListener { _, isChecked ->
                inkViewModel.toggleRecognition(isVisible = isChecked)
            }
            iinkModelPreviewSwitch.setOnCheckedChangeListener { _, isChecked ->
                iinkModelPreviewLayout.visibility = if (isChecked) View.VISIBLE else View.GONE
            }
            settingsBtn.setOnClickListener { showGenerationSettings() }
        }
    }

    override fun onStop() {
        // Dismissing here avoids leaking the dialog window, its settings are already persisted.
        settingsDialog?.dismiss()

        inkViewModel.saveInk {
            // no op
        }
        with(binding) {
            inkView.strokesListener = null
            undoBtn.setOnClickListener(null)
            redoBtn.setOnClickListener(null)
            clearInkBtn.setOnClickListener(null)
            recognitionSwitch.setOnCheckedChangeListener(null)
            settingsBtn.setOnClickListener(null)
        }

        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
//        inkViewModel.displayMetrics = null
    }


    private val strokeLock = Any()
    private val refinedStrokes = mutableListOf<String>()
    private val unrefinableStrokes = mutableListOf<String>()
    /** App stroke ids handed to a refinement that has not completed yet. */
    private val refiningStrokes = mutableSetOf<String>()

    // Refinements run in the background, one line after the other, while the user keeps writing.
    private val refinementJobs by lazy { SupervisorJob(lifecycleScope.coroutineContext.job) }
    private val refinementMutex = Mutex()
    /** Refines the current line once the user has stopped writing for [IDLE_REFINEMENT_DELAY_MS]. */
    private var idleRefinementJob: Job? = null

    private var lastProfile: GenerationProfile = GenerationProfile()

    private var settingsDialog: AlertDialog? = null

    private fun cancelRefinement() {
        refinementJobs.cancelChildren()
        synchronized(strokeLock) { refiningStrokes.clear() }
        binding.progress.visibility = View.GONE
    }

    /** Whether this event happened over the ink canvas rather than over the surrounding controls. */
    private fun MotionEvent.isOnCanvas(): Boolean {
        val canvasLocation = IntArray(2)
        binding.inkView.getLocationOnScreen(canvasLocation)
        val x = rawX.toInt()
        val y = rawY.toInt()
        return x >= canvasLocation[0] && x < canvasLocation[0] + binding.inkView.width
                && y >= canvasLocation[1] && y < canvasLocation[1] + binding.inkView.height
    }

    /** Strokes written by the user that are neither refined, unrefinable, nor being refined. */
    private fun pendingStrokes(): List<GoogleInkStroke> = synchronized(strokeLock) {
        inkViewModel.strokes.value?.filterNot { googleInkStroke ->
            googleInkStroke.refined || googleInkStroke.id in refinedStrokes || googleInkStroke.id in unrefinableStrokes || googleInkStroke.id in refiningStrokes
        } ?: emptyList()
    }

    private fun GoogleInkStroke.bounds(): RectF? {
        val inputs = stroke.inputs
        if (inputs.size == 0) return null
        val bounds = RectF(inputs[0].x, inputs[0].y, inputs[0].x, inputs[0].y)
        for (index in 1 until inputs.size) {
            bounds.union(inputs[index].x, inputs[index].y)
        }
        return bounds
    }

    /**
     * Whether putting the pen down at ([x], [y]) (in ink view coordinates) starts a new line, compared to the
     * line the pending strokes are being written on: the vertical band of the last pending stroke,
     * extended with the pending strokes that overlap it.
     */
    private fun isNewLine(x: Float, y: Float, pendingStrokes: List<GoogleInkStroke>): Boolean {
        val strokeBounds = pendingStrokes.mapNotNull { it.bounds() }
        val line = RectF(strokeBounds.lastOrNull() ?: return false)
        strokeBounds.forEach { bounds ->
            if (bounds.top <= line.bottom && bounds.bottom >= line.top) {
                line.union(bounds)
            }
        }
        val minLineHeight = MIN_LINE_HEIGHT_MM / 25.4f * resources.displayMetrics.ydpi
        val lineHeight = maxOf(line.height(), minLineHeight)
        return when {
            // Clearly below the line (allowing for punctuation and descenders).
            y > line.bottom + lineHeight * 0.5f -> true
            // Clearly above the line (allowing for accents and i-dots).
            y < line.top - lineHeight -> true
            // Back to the left in the lower part of the line: a new line written close below.
            // Going back left within a line (i-dots, t-bars, accents) happens in its upper part.
            else -> x < line.centerX() && y > line.top + line.height() * 0.6f
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        // Tapping the toolbar (settings, switches...) with the pen must neither trigger nor interrupt a refinement.
        if (ev?.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS && ev.isOnCanvas()) {
            when (generationViewModel.settings.refinementMode) {
                RefinementMode.SINGLE_LINE -> dispatchSingleLineRefinement(ev)
                RefinementMode.PEN_UP -> dispatchPenUpRefinement(ev)
            }
        }

        return super.dispatchTouchEvent(ev)
    }

    /**
     * [RefinementMode.SINGLE_LINE]: putting the pen down on a new line refines the line written so far, while the
     * user keeps writing. Lifting the pen and not writing anymore refines the current line too.
     */
    private fun dispatchSingleLineRefinement(ev: MotionEvent) {
        when (ev.action) {
            MotionEvent.ACTION_DOWN -> {
                val canvasLocation = IntArray(2)
                binding.inkView.getLocationOnScreen(canvasLocation)
                idleRefinementJob?.cancel()
                val pendingStrokes = pendingStrokes()
                if (pendingStrokes.isNotEmpty() && isNewLine(ev.rawX - canvasLocation[0], ev.rawY - canvasLocation[1], pendingStrokes)) {
                    refineLine(pendingStrokes.map { it.id })
                }
            }
            MotionEvent.ACTION_UP -> scheduleRefinement(IDLE_REFINEMENT_DELAY_MS)
        }
    }

    /**
     * [RefinementMode.PEN_UP]: lifting the pen refines everything written so far shortly after, and putting the
     * pen down again starts a new writing session, which interrupts the refinement in progress.
     */
    private fun dispatchPenUpRefinement(ev: MotionEvent) {
        when (ev.action) {
            MotionEvent.ACTION_DOWN -> cancelRefinement()
            MotionEvent.ACTION_UP -> scheduleRefinement(PEN_UP_REFINEMENT_DELAY_MS)
        }
    }

    /** Refines the pending strokes once the pen has stayed up for [delayMs]. */
    private fun scheduleRefinement(delayMs: Long) {
        idleRefinementJob?.cancel()
        idleRefinementJob = lifecycleScope.launch(refinementJobs) {
            delay(delayMs)
            val pendingStrokes = pendingStrokes()
            if (pendingStrokes.isNotEmpty()) {
                refineLine(pendingStrokes.map { it.id })
            }
        }
    }

    private fun refineLine(googleIds: List<String>) {
        synchronized(strokeLock) { refiningStrokes += googleIds }
        // Resolved now, on the main thread where the mapping is maintained.
        val iinkIds = inkViewModel.strokeIdsMapping.filterValues { it in googleIds }.keys.toList()

        lifecycleScope.launch(refinementJobs + Dispatchers.IO) {
            try {
                refinementMutex.withLock {
                    withContext(Dispatchers.Main) {
                        binding.progress.visibility = View.VISIBLE
                    }
                    refine(googleIds.toMutableList(), iinkIds.toMutableList())
                }
            } finally {
                synchronized(strokeLock) { refiningStrokes -= googleIds.toSet() }
                withContext(NonCancellable + Dispatchers.Main) {
                    if (!refinementMutex.isLocked) binding.progress.visibility = View.GONE
                }
            }
        }
    }

    private suspend fun refine(notAlreadyRefinedGoogleId: MutableList<String>, toRefineIInkId: MutableList<String>) {
        if (toRefineIInkId.isEmpty()) return

        val offscreenEditor = inkViewModel.offscreenEditor ?: return

        val generationExportParams = offscreenEditor.engine.createParameterSet().apply {
            setBoolean("export.jiix.strokes", true)
            setBoolean("export.jiix.text.lines", true)
            setBoolean("export.jiix.text.chars", true)
            setBoolean("export.jiix.text.words", true)
            setBoolean("export.jiix.bounding-box", true)
        }

        try {
            offscreenEditor.waitForIdle()
            val jiix = offscreenEditor.export_(toRefineIInkId.toTypedArray(), MimeType.JIIX, generationExportParams)

            val (_, nonTextIinkIds) = filterTextJiix(jiix)

            // Map non-text iink stroke IDs → Google Ink stroke IDs and mark as unrefinable
            val nonTextGoogleIds = nonTextIinkIds.mapNotNull { inkViewModel.strokeIdsMapping[it] }
            if (nonTextGoogleIds.isNotEmpty()) {
                synchronized(strokeLock) {
                    toRefineIInkId -= nonTextIinkIds
                    notAlreadyRefinedGoogleId -= nonTextGoogleIds.toSet()
                    unrefinableStrokes += nonTextGoogleIds
                }
            }

            if (toRefineIInkId.isEmpty()) return

            val textJiix = offscreenEditor.export_(toRefineIInkId.toTypedArray(), MimeType.JIIX, generationExportParams)

            // Build a handwriting profile from only the strokes being refined
            val newProfile = if (binding.learnProfile.isChecked) {
                val iinkFileForProfile = inkViewModel.exportStrokesToTempFile(toRefineIInkId) ?: return
                generationViewModel.buildProfile(iinkFileForProfile).also {
                    if (it.isValid()) {
                        lastProfile = it
                    }
                }
            } else {
                GenerationProfile()
            }

            val newPointerEvents = generationViewModel.generate(textJiix, if (newProfile.isValid()) newProfile else lastProfile)
            if (newPointerEvents.isNotEmpty()) {
                val newStrokes = inkViewModel.replaceStrokes(newPointerEvents, toRefineIInkId.toList()) { animatedIds ->
                    binding.inkView.setPendingAnimatedIds(animatedIds)
                }

                synchronized(strokeLock) {
                    refinedStrokes += newStrokes
                }
            } else {
                synchronized(strokeLock) {
                    unrefinableStrokes += notAlreadyRefinedGoogleId
                }
            }
        } catch (e: IllegalArgumentException) {
            // The strokes captured for refinement may no longer be valid in the offscreen
            // editor by the time export_ runs (e.g. an undo, clear or erase gesture raced with this
            // refinement). Abandon this refinement attempt; the strokes stay un-refined and
            // will be retried when the next line is started.
            Log.e(TAG, "Failed to export strokes for refinement", e)
        }
    }

    private fun onRecognitionUpdate(recognitionFeedback: RecognitionFeedback) {
        with(binding) {
            recognitionContent.removeAllViews()

            inkView.alpha = if (recognitionFeedback.isVisible) .25f else 1f

            if (recognitionFeedback.isVisible) {
                recognitionFeedback.items.forEach { item ->
                    val customView = RecognitionItemView(this@MainActivity, item)
                    recognitionContent.addView(customView)
                }
            }
        }
    }

    private fun onIInkModelUpdate(htmlExport: String) {
        binding.iinkModelPreview.loadData(htmlExport, "text/html", Charsets.UTF_8.toString())
    }

    private fun onUndoRedoStateUpdate(editorHistoryState: EditorHistoryState) {
        with(binding) {
            undoBtn.isEnabled = editorHistoryState.canUndo
            redoBtn.isEnabled = editorHistoryState.canRedo
        }
    }

    /**
     * Listen for strokes from GoogleInkStrokeView
     */
    inner class StrokesListener: GoogleInkStrokeView.StrokesListener {
        override fun onStrokeAdded(stroke: GoogleInkStroke) {
            inkViewModel.addStroke(stroke)
        }
    }

    // Returns the text-only JIIX and the iink stroke IDs found in non-text elements.
    private fun filterTextJiix(jiix: String): Pair<String?, Set<String>> {
        val root = Gson().fromJson(jiix, JsonObject::class.java)
        val elements = root.getAsJsonArray("elements")
        return if (elements != null) {
            val textElements = JsonArray()
            val nonTextIinkIds = mutableSetOf<String>()
            elements.forEach { el ->
                if (el.asJsonObject.get("type")?.asString == "Text") {
                    textElements.add(el)
                } else {
                    nonTextIinkIds += extractStrokeIds(el)
                }
            }
            val textJiix = if (textElements.size() > 0) {
                root.add("elements", textElements)
                Gson().toJson(root)
            } else null
            textJiix to nonTextIinkIds
        } else {
            // Single element
            if (root.get("type")?.asString == "Text") jiix to emptySet()
            else null to extractStrokeIds(root)
        }
    }

    private fun extractStrokeIds(element: JsonElement): Set<String> {
        val ids = mutableSetOf<String>()
        when {
            element.isJsonObject -> {
                val obj = element.asJsonObject
                obj.entrySet().forEach { (key, value) ->
                    if (key == "items" && value.isJsonArray) {
                        // Collect the id from each entry in "items" arrays directly.
                        value.asJsonArray.forEach { item ->
                            if (item.isJsonObject) {
                                item.asJsonObject.get("id")?.asString?.let { ids.add(it) }
                            }
                        }
                    } else {
                        // Recurse into expressions, operands, etc.
                        ids += extractStrokeIds(value)
                    }
                }
            }
            element.isJsonArray -> element.asJsonArray.forEach { ids += extractStrokeIds(it) }
            else -> {} // JsonNull, primitives
        }
        return ids
    }

    private fun showGenerationSettings() {
        if (settingsDialog != null) return

        val settings = generationViewModel.settings
        val dialogBinding = DialogGenerationSettingsBinding.inflate(layoutInflater)

        with(dialogBinding) {
            // Session parameters: they are read at each refinement, so persisting them as they change is enough.
            stylizationStrength.max = GenerationSettings.STYLIZATION_STRENGTH_STEP_COUNT
            stylizationStrength.progress = settings.stylizationStrengthStep
            stylizationStrengthValue.text = formatStylizationStrength(stylizationStrength.progress)
            stylizationStrength.setOnSeekBarChangeListener(onSeekBarProgress { progress ->
                stylizationStrengthValue.text = formatStylizationStrength(progress)
                settings.stylizationStrengthStep = progress
            })

            refinementStrength.max = RefinementStrength.entries.size - 1
            refinementStrength.progress = settings.refinementStrength.ordinal
            refinementStrengthValue.text = settings.refinementStrength.label
            refinementStrength.setOnSeekBarChangeListener(onSeekBarProgress { progress ->
                val strength = RefinementStrength.fromOrdinal(progress)
                refinementStrengthValue.text = strength.label
                settings.refinementStrength = strength
            })

            refinementMode.check(when (settings.refinementMode) {
                RefinementMode.SINGLE_LINE -> R.id.refinement_mode_single_line
                RefinementMode.PEN_UP -> R.id.refinement_mode_pen_up
            })
            refinementMode.setOnCheckedChangeListener { _, checkedId ->
                settings.refinementMode = when (checkedId) {
                    R.id.refinement_mode_pen_up -> RefinementMode.PEN_UP
                    else -> RefinementMode.SINGLE_LINE
                }
            }
        }

        settingsDialog = AlertDialog.Builder(this)
                .setTitle("Generation settings")
                .setView(dialogBinding.root)
                .setPositiveButton(android.R.string.ok, null)
                .create()
                .apply {
                    setOnDismissListener { settingsDialog = null }
                    show()
                }
    }

    private fun onSeekBarProgress(onProgress: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) = onProgress(progress)

        override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

        override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
    }

    private fun formatStylizationStrength(progress: Int): String =
            String.format(Locale.US, "%.1f",
                    progress / GenerationSettings.STYLIZATION_STRENGTH_STEP_COUNT.toDouble())

    companion object {
        private const val TAG = "MainActivity"

        /** Smallest height assumed for a line of handwriting, so that a line made of flat strokes (dashes...) still has a height. */
        private const val MIN_LINE_HEIGHT_MM = 5f

        /** How long the pen must stay up before the current line is refined, when no new line is started. */
        private const val IDLE_REFINEMENT_DELAY_MS = 2000L

        /** How long the pen must stay up before everything written so far is refined, in [RefinementMode.PEN_UP]. */
        private const val PEN_UP_REFINEMENT_DELAY_MS = 300L
    }
}