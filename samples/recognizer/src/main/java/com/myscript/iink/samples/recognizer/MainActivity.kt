/*
 * Copyright (c) MyScript. All rights reserved.
 */
package com.myscript.iink.samples.recognizer

import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.gson.Gson
import com.myscript.iink.IRecognizerListener
import com.myscript.iink.MimeType
import com.myscript.iink.PointerEvent
import com.myscript.iink.PointerEventType
import com.myscript.iink.PointerType
import com.myscript.iink.Recognizer
import com.myscript.iink.RecognizerError
import com.myscript.iink.samples.recognizer.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Showcases the iink SDK Recognizer API with the "Raw Content" type.
 *
 * Like the batch-mode sample, ink is loaded from a pointerEvents.json file and processed without
 * any user interface, but here no Editor, Renderer, ContentPackage or font metrics are needed:
 * the Recognizer takes pointer events and directly returns a JIIX result describing the text,
 * math, shapes and drawings found in the ink.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private var useCustomInputFile = false
    private var lastResult: RecognitionResult? = null

    private data class RecognitionResult(
        val jiix: String,
        val strokeCount: Int,
        val incremental: Boolean,
        val durationMs: Long,
        val resultChangedCount: Int,
        val errors: List<String>
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.main) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        val engine = IInkApplication.getEngine()
        if (engine == null) {
            // The certificate provided is incorrect, you need to use the one provided by MyScript
            AlertDialog.Builder(this)
                .setTitle(R.string.app_error_invalid_certificate_title)
                .setMessage(R.string.app_error_invalid_certificate_message)
                .setPositiveButton(android.R.string.ok) { _, _ -> finishAndRemoveTask() }
                .setCancelable(false)
                .show()
            return
        }

        // Configure recognition.
        // Recognizers read their settings from the engine configuration, under the "recognizer." prefix,
        // at creation time.
        engine.configuration.apply {
            val confDir = "zip://${application.packageCodePath}!/assets/conf"
            setStringArray("configuration-manager.search-path", arrayOf(confDir))
            setStringArray("recognizer.configuration-manager.search-path", arrayOf(confDir))
            setString("content-package.temp-folder", cacheDir.absolutePath)

            // Language used for the text blocks found in the raw content.
            // mul_Latn is a "sequence" language: it requires the raw-content2 analyzer configured below.
            setString("recognizer.lang", LANGUAGE)
        }

        binding.pickFile.setOnClickListener {
            pickFileLauncher.launch(arrayOf("application/json", "application/*", "text/*"))
        }
        binding.removeFile.setOnClickListener { setCustomInputFile(false) }
        binding.execute.setOnClickListener { execute() }
        binding.viewJiix.setOnClickListener { showJiix() }
        binding.saveJiix.setOnClickListener { saveJiixLauncher.launch(EXPORT_FILE_NAME) }
    }

    // region Input file selection

    private val pickFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@registerForActivityResult
        contentResolver.openInputStream(uri)?.use { inputStream ->
            Files.copy(inputStream, customInputFile().toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        setCustomInputFile(true)
    }

    private fun setCustomInputFile(enabled: Boolean) {
        useCustomInputFile = enabled
        binding.removeFile.visibility = if (enabled) View.VISIBLE else View.GONE
        binding.pickFile.visibility = if (enabled) View.GONE else View.VISIBLE
        binding.fileDescription.setText(if (enabled) R.string.input_custom_file_description else R.string.input_embedded_description)
        binding.sampleGroup.visibility = if (enabled) View.GONE else View.VISIBLE
    }

    private fun customInputFile() = File(cacheDir, CUSTOM_INPUT_FILE_NAME)

    // endregion

    // region Recognition

    private fun execute() {
        val classificationTypes = buildList {
            if (binding.classificationText.isChecked) add("text")
            if (binding.classificationMath.isChecked) add("math")
            if (binding.classificationShape.isChecked) add("shape")
            if (binding.classificationDrawing.isChecked) add("drawing")
        }
        val recognitionTypes = buildList {
            if (binding.recognitionText.isChecked) add("text")
            if (binding.recognitionMath.isChecked) add("math")
            if (binding.recognitionShape.isChecked) add("shape")
        }
        val incremental = binding.modeGroup.checkedRadioButtonId == R.id.mode_incremental
        val exportStrokes = binding.outputStrokes.isChecked
        val sampleAsset = when (binding.sampleGroup.checkedRadioButtonId) {
            R.id.sample_text -> "pointerEvents/text.json"
            R.id.sample_math -> "pointerEvents/math.json"
            R.id.sample_diagram -> "pointerEvents/diagram.json"
            else -> "pointerEvents/raw-content.json"
        }

        setBusy(true)
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.Default) {
                runCatching {
                    val strokes = loadStrokes(sampleAsset)
                    recognize(strokes, classificationTypes, recognitionTypes, incremental, exportStrokes)
                }
            }
            setBusy(false)
            outcome
                .onSuccess { showResult(it) }
                .onFailure { error ->
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(R.string.error_title)
                        .setMessage(error.message ?: error.toString())
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
        }
    }

    private fun loadStrokes(assetPath: String): List<Stroke> {
        val customFile = customInputFile()
        val inputStream = if (useCustomInputFile && customFile.exists()) FileInputStream(customFile) else assets.open(assetPath)
        val file = InputStreamReader(inputStream).use { reader -> Gson().fromJson(reader, PointerEventsFile::class.java) }
        val strokes = file?.strokes.orEmpty().filter { it.size > 0 }
        require(strokes.isNotEmpty()) { getString(R.string.error_no_stroke) }
        return strokes
    }

    private fun recognize(
        strokes: List<Stroke>,
        classificationTypes: List<String>,
        recognitionTypes: List<String>,
        incremental: Boolean,
        exportStrokes: Boolean
    ): RecognitionResult {
        val engine = requireNotNull(IInkApplication.getEngine())

        engine.configuration.apply {
            // Which content types the ink classifier may output. A stroke cannot be classified in a removed
            // type: it falls back to the most likely remaining one.
            setStringArray("recognizer.raw-content.classification.types", classificationTypes.toTypedArray())
            // Which classified blocks are actually recognized (labels in the JIIX). Others only get their bounding box.
            setStringArray("recognizer.raw-content.recognition.types", recognitionTypes.toTypedArray())
        }

        // The scale converts input coordinates into millimeters: here input events are in pixels.
        val displayMetrics = resources.displayMetrics
        val scaleX = INCH_IN_MILLIMETER / displayMetrics.xdpi
        val scaleY = INCH_IN_MILLIMETER / displayMetrics.ydpi

        val resultChangedCount = AtomicInteger(0)
        val errors = Collections.synchronizedList(mutableListOf<String>())

        return engine.createRecognizer(scaleX, scaleY, RECOGNIZER_TYPE).use { recognizer ->
            recognizer.configuration.apply {
                setBoolean("export.jiix.bounding-box", true)
                // Strokes (in mm) can be included in the JIIX, e.g. to display the ink along with the result
                setBoolean("export.jiix.strokes", exportStrokes)
            }

            recognizer.addListener(object : IRecognizerListener {
                override fun resultChanged(recognizer: Recognizer, result: String) {
                    // Called on a worker thread each time a new recognition result is available
                    resultChangedCount.incrementAndGet()
                }

                override fun onError(recognizer: Recognizer, err: RecognizerError, message: String) {
                    errors += "$err: $message"
                }
            })

            val start = SystemClock.elapsedRealtime()
            if (incremental) {
                // Incremental: strokes are sent one by one, as a live pen would do,
                // and recognition runs in the background while ink keeps coming.
                feedIncrementally(recognizer, strokes, displayMetrics)
            } else {
                // Batch: all strokes in a single call, recognition runs once.
                recognizer.pointerEvents(toPointerEvents(strokes, displayMetrics))
            }
            recognizer.waitForIdle()
            val durationMs = SystemClock.elapsedRealtime() - start

            // JIIX is the only result format supported by the Raw Content recognizer
            val jiix = recognizer.getResult(MimeType.JIIX)

            RecognitionResult(
                jiix = jiix,
                strokeCount = strokes.size,
                incremental = incremental,
                durationMs = durationMs,
                resultChangedCount = resultChangedCount.get(),
                errors = errors.toList()
            )
        }
    }

    private fun toPointerEvents(strokes: List<Stroke>, displayMetrics: DisplayMetrics): Array<PointerEvent> {
        val events = ArrayList<PointerEvent>()
        strokes.forEach { stroke ->
            val last = stroke.size - 1
            for (index in 0..last) {
                val type = when (index) {
                    0 -> PointerEventType.DOWN
                    last -> PointerEventType.UP
                    else -> PointerEventType.MOVE
                }
                events += stroke.pointerEvent(index, type, displayMetrics)
            }
            if (last == 0) events += stroke.pointerEvent(0, PointerEventType.UP, displayMetrics)
        }
        return events.toTypedArray()
    }

    private fun feedIncrementally(recognizer: Recognizer, strokes: List<Stroke>, displayMetrics: DisplayMetrics) {
        strokes.forEach { stroke ->
            val last = stroke.size - 1
            recognizer.pointerDown(stroke.xPx(0, displayMetrics), stroke.yPx(0, displayMetrics), stroke.timestamp(0), stroke.pressure(0))
            for (index in 1 until last) {
                recognizer.pointerMove(stroke.xPx(index, displayMetrics), stroke.yPx(index, displayMetrics), stroke.timestamp(index), stroke.pressure(index))
            }
            recognizer.pointerUp(stroke.xPx(last, displayMetrics), stroke.yPx(last, displayMetrics), stroke.timestamp(last), stroke.pressure(last))
        }
    }

    // Input files are in mm: convert to pixels, as an application capturing touch events would provide them
    private fun Stroke.xPx(index: Int, dm: DisplayMetrics) = x(index) / INCH_IN_MILLIMETER * dm.xdpi
    private fun Stroke.yPx(index: Int, dm: DisplayMetrics) = y(index) / INCH_IN_MILLIMETER * dm.ydpi

    private fun Stroke.pointerEvent(index: Int, type: PointerEventType, dm: DisplayMetrics) = PointerEvent().also {
        it.eventType = type
        it.x = xPx(index, dm)
        it.y = yPx(index, dm)
        it.t = timestamp(index)
        it.f = pressure(index)
        it.pointerType = pointerType ?: PointerType.PEN
        it.pointerId = pointerId
    }

    // endregion

    // region Result display

    private fun setBusy(busy: Boolean) {
        binding.progress.visibility = if (busy) View.VISIBLE else View.GONE
        binding.execute.isEnabled = !busy
        binding.pickFile.isEnabled = !busy
        binding.removeFile.isEnabled = !busy
    }

    private fun showResult(result: RecognitionResult) {
        lastResult = result

        binding.resultSection.visibility = View.VISIBLE

        val mode = getString(if (result.incremental) R.string.mode_incremental else R.string.mode_batch)
        val stats = StringBuilder(
            getString(R.string.result_stats, result.strokeCount, mode, result.durationMs, result.resultChangedCount)
        )
        result.errors.forEach { stats.append('\n').append(it) }
        binding.resultStats.text = stats

        binding.resultSummary.text = summarize(result.jiix)

        binding.main.post { binding.main.smoothScrollTo(0, binding.resultSection.top) }
    }

    /**
     * Lists the top-level elements of the JIIX result, one per line, with their recognized label:
     *   { "type": "Raw Content", "elements": [ { "type": "Text", "label": ... }, { "type": "Shape", "elements": [...] }, ... ] }
     */
    private fun summarize(jiix: String): String {
        val elements = try {
            JSONObject(jiix).optJSONArray("elements") ?: JSONArray()
        } catch (e: Exception) {
            return getString(R.string.result_empty)
        }
        if (elements.length() == 0) return getString(R.string.result_empty)

        return (0 until elements.length()).mapNotNull { elements.optJSONObject(it) }.joinToString("\n") { element ->
            val type = element.optString("type")
            val label = if (element.has("label")) element.optString("label").replace('\n', '⏎').trim() else ""
            when {
                label.isNotEmpty() -> "• $type: $label"
                type == "Shape" -> "• $type: " + (0 until (element.optJSONArray("elements")?.length() ?: 0))
                    .mapNotNull { element.optJSONArray("elements")?.optJSONObject(it)?.optString("kind")?.takeIf { k -> k.isNotEmpty() } }
                    .joinToString(", ")
                else -> "• $type"
            }
        }
    }

    private fun showJiix() {
        val jiix = lastResult?.jiix ?: return
        val pretty = try {
            JSONObject(jiix).toString(2)
        } catch (e: Exception) {
            jiix
        }
        val text = if (pretty.length > MAX_DISPLAYED_JIIX) pretty.take(MAX_DISPLAYED_JIIX) + "\n…" else pretty

        val padding = (16 * resources.displayMetrics.density).toInt()
        val textView = TextView(this).apply {
            this.text = text
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(padding, padding, padding, padding)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.result_jiix_title)
            .setView(ScrollView(this).apply { addView(textView) })
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private val saveJiixLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        val jiix = lastResult?.jiix ?: return@registerForActivityResult
        uri ?: return@registerForActivityResult
        contentResolver.openOutputStream(uri)?.use { it.write(jiix.toByteArray()) }
        Toast.makeText(this, R.string.result_saved, Toast.LENGTH_SHORT).show()
    }

    // endregion

    companion object {
        private const val RECOGNIZER_TYPE = "Raw Content"
        // Multilingual Latin: one text resource covering English, French, German, Spanish, Italian...
        // Requires conf/mul_Latn.conf and resources/handwriting_recognition/mul_Latn-text.res in the assets.
        private const val LANGUAGE = "mul_Latn"
        private const val INCH_IN_MILLIMETER = 25.4f

        private const val CUSTOM_INPUT_FILE_NAME = "customInputFile"
        private const val EXPORT_FILE_NAME = "recognizer.jiix"
        private const val MAX_DISPLAYED_JIIX = 200_000
    }
}
