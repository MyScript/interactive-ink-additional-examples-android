// Copyright @ MyScript. All rights reserved.

package com.myscript.iink.refinement.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.WebSettings
import android.webkit.WebViewClient
import android.widget.SeekBar
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ShareCompat
import androidx.core.content.FileProvider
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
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

//        inkViewModel.displayMetrics = resources.displayMetrics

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
        inkViewModel.historyChange.observe(this, ::onHistoryChange)
        inkViewModel.iinkJIIX.observe(this, ::onIInkJIIXUpdate)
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
            exportBtn.setOnClickListener {
                inkViewModel.saveInk {
                    val iinkFile = inkViewModel.contentFile
                    val exportedFile = File(cacheDir, iinkFile.name)
                    iinkFile.copyTo(exportedFile, true)

                    val jiixFile = File(cacheDir, "export.jiix").apply {
                        delete()
                        printWriter().use { out ->
                            out.print(iinkJiix.text)
                        }
                    }

                    val authority = "com.myscript.iink.offscreen.demo.export"
                    val iinkUri = FileProvider.getUriForFile(this@MainActivity, authority, exportedFile)
                    val jiixUri = FileProvider.getUriForFile(this@MainActivity, authority, jiixFile)

                    ShareCompat.IntentBuilder(this@MainActivity)
                            .setType("*/*")
                            .addStream(iinkUri)
                            .addStream(jiixUri)
                            .startChooser()
                }
            }

            recognitionSwitch.setOnCheckedChangeListener { _, isChecked ->
                inkViewModel.toggleRecognition(isVisible = isChecked)
            }
            iinkModelPreviewSwitch.setOnCheckedChangeListener { _, isChecked ->
                iinkModelPreviewLayout.visibility = if (isChecked) View.VISIBLE else View.GONE
            }
            iinkJiixSwitch.setOnCheckedChangeListener { _, isChecked ->
                iinkJiixLayout.visibility = if (isChecked) View.VISIBLE else View.GONE
            }
            settingsBtn.setOnClickListener { showGenerationSettings() }
            iinkJiix.movementMethod = ScrollingMovementMethod()
            iinkJiix.setOnLongClickListener {
                // Copy the text to the clipboard
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText("jiix", iinkJiix.text)
                clipboard.setPrimaryClip(clip)

                val initialDimen = resources.getDimension(R.dimen.iink_model_preview_size).toInt()
                if (iinkJiixLayout.layoutParams.width == initialDimen) {
                    iinkContainer.layoutParams = iinkContainer.layoutParams.apply {
                        height = MATCH_PARENT
                        width = MATCH_PARENT
                    }
                    iinkJiixLayout.layoutParams = iinkJiixLayout.layoutParams.apply {
                        height = MATCH_PARENT
                        width = MATCH_PARENT
                    }

                    iinkJiix.post {
                        iinkJiix.text = inkViewModel.fullJIIX
                    }
                } else {
                    iinkContainer.layoutParams = iinkContainer.layoutParams.apply {
                        height = WRAP_CONTENT
                        width = WRAP_CONTENT
                    }
                    iinkJiixLayout.layoutParams = iinkJiixLayout.layoutParams.apply {
                        height = initialDimen
                        width = initialDimen
                    }

                    iinkJiix.post {
                        iinkJiix.text = inkViewModel.iinkJIIX.value
                    }
                }

                true
            }
        }
    }

    override fun onStop() {
        // Dismissing here also applies its settings, while this activity is still valid.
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

    private var refinementJob: Job? = null

    private var lastProfile: GenerationProfile = GenerationProfile()

    private var settingsDialog: AlertDialog? = null

    private fun cancelRefinement() {
        refinementJob?.cancel()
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

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev?.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS && ev.action == MotionEvent.ACTION_DOWN) {
            cancelRefinement()
        }

        // Only lifting the pen off the canvas ends a writing session: tapping the toolbar or the
        // switches with the pen must not schedule a refinement, or it would refine again the strokes
        // an undo has just restored.
        if (ev?.action == MotionEvent.ACTION_UP && ev.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS && ev.isOnCanvas()) {
            refinementJob?.cancel()
            refinementJob = lifecycleScope.launch(Dispatchers.IO) {
                delay(300L)

                withContext(Dispatchers.Main) {
                    binding.progress.visibility = View.VISIBLE
                }

                val notAlreadyRefinedGoogleId = synchronized(strokeLock) {
                    inkViewModel.strokes.value?.filterNot { googleInkStroke -> googleInkStroke.refined || googleInkStroke.id in refinedStrokes || googleInkStroke.id in unrefinableStrokes }?.map { googleInkStroke -> googleInkStroke.id } ?: emptyList()
                }.toMutableList()

                val toRefineIInkId = inkViewModel.strokeIdsMapping.filter { mapEntry ->
                    mapEntry.value in (notAlreadyRefinedGoogleId)
                }.keys.toMutableList()

                if (toRefineIInkId.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        binding.progress.visibility = View.GONE
                    }
                    return@launch
                }

                val offscreenEditor = inkViewModel.offscreenEditor ?: return@launch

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

                    if (toRefineIInkId.isEmpty()) {
                        withContext(Dispatchers.Main) {
                            binding.progress.visibility = View.GONE
                        }
                        return@launch
                    }

                    val textJiix = offscreenEditor.export_(toRefineIInkId.toTypedArray(), MimeType.JIIX, generationExportParams)

                    // Build a handwriting profile from only the strokes being refined
                    val newProfile = if (binding.learnProfile.isChecked) {
                        val iinkFileForProfile = inkViewModel.exportStrokesToTempFile(toRefineIInkId) ?: return@launch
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
                    // editor by the time export_ runs (e.g. an undo or clear raced with this
                    // refinement). Abandon this refinement attempt; the strokes stay un-refined and
                    // will simply be retried on the next pen lift.
                    Log.e(TAG, "Failed to export strokes for refinement", e)
                }

                withContext(Dispatchers.Main) {
                    binding.progress.visibility = View.GONE
                }
            }
        }

        return super.dispatchTouchEvent(ev)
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
            undoBtn.alpha = if (editorHistoryState.canUndo) 1f else DISABLED_ALPHA
            redoBtn.isEnabled = editorHistoryState.canRedo
            redoBtn.alpha = if (editorHistoryState.canRedo) 1f else DISABLED_ALPHA
        }
    }

    private fun onHistoryChange(historyChange: HistoryChange) {
        synchronized(strokeLock) {
            // Strokes that left the model must not keep a refinement verdict attached to them, and a
            // stroke an undo brought back becomes a refinement candidate again: undoing a refinement
            // that fired too early, writing the rest and refining the whole thing is a valid scenario.
            refinedStrokes -= historyChange.removedStrokeIds
            unrefinableStrokes -= historyChange.removedStrokeIds
        }
    }

    private fun onIInkJIIXUpdate(jiixExport: String) {
        binding.iinkJiix.text = jiixExport
        binding.iinkJiix.scrollTo(0, 0)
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

    private fun getBootstrapValueText(progress: Int): String {
        return if (progress == 0) "Off" else "${progress - 1}"
    }

    private fun showGenerationSettings() {
        if (settingsDialog != null) return

        val settings = generationViewModel.settings
        val dialogBinding = DialogGenerationSettingsBinding.inflate(layoutInflater)

        with(dialogBinding) {
            // Session parameters: they are read at each refinement, so persisting them as they change is enough.
            fidelityReadability.max = GenerationSettings.Companion.FIDELITY_READABILITY_STEP_COUNT
            fidelityReadability.progress = settings.fidelityVsReadabilityStep
            fidelityReadabilityValue.text = formatFidelityVsReadability(fidelityReadability.progress)
            fidelityReadability.setOnSeekBarChangeListener(onSeekBarProgress { progress ->
                fidelityReadabilityValue.text = formatFidelityVsReadability(progress)
                settings.fidelityVsReadabilityStep = progress
            })

            // Init parameter: only taken into account by the next generator, created when this panel closes.
            bootstrapStepCount.max = GenerationSettings.Companion.BOOTSTRAP_STEP_COUNT_MAX
            bootstrapStepCount.progress = if (!settings.enableInkBootstrap) 0 else settings.bootstrapStepCount + 1
            bootstrapStepCountValue.text = getBootstrapValueText(bootstrapStepCount.progress)
            bootstrapStepCount.setOnSeekBarChangeListener(onSeekBarProgress { progress ->
                bootstrapStepCountValue.text = getBootstrapValueText(progress)
                settings.bootstrapStepCount = progress - 1
                settings.enableInkBootstrap = progress > 0
            })
        }

        settingsDialog = AlertDialog.Builder(this)
                .setTitle("Generation settings")
                .setView(dialogBinding.root)
                .setPositiveButton(android.R.string.ok, null)
                .create()
                .apply {
                    setOnDismissListener {
                        settingsDialog = null
                        if (generationViewModel.isBootstrapStepCountStale) {
                            // Cancel the whole refinement rather than just the generation, so that its
                            // strokes are refined again later instead of being marked as unrefinable.
                            cancelRefinement()
                            generationViewModel.applyBootstrapStepCount()
                        }
                    }
                    show()
                }
    }

    private fun onSeekBarProgress(onProgress: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) = onProgress(progress)

        override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

        override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
    }

    private fun formatFidelityVsReadability(progress: Int): String =
            String.format(Locale.US, "%.1f",
                    progress / GenerationSettings.Companion.FIDELITY_READABILITY_STEP_COUNT.toDouble())

    companion object {
        private const val TAG = "MainActivity"
        private const val JIIX_EXPORT_FILENAME = "refinement_export.jiix"
        private const val DISABLED_ALPHA = 0.3f
    }
}