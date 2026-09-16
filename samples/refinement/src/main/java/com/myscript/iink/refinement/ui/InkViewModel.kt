// Copyright @ MyScript. All rights reserved.

package com.myscript.iink.refinement.ui

import android.graphics.PointF
import android.graphics.Typeface
import android.util.DisplayMetrics
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.google.gson.Gson
import com.google.ink.GoogleInkStroke
import com.myscript.iink.ChangesetOperation
import com.myscript.iink.ChangesetOperationType
import com.myscript.iink.ContentPart
import com.myscript.iink.EditorError
import com.myscript.iink.Engine
import com.myscript.iink.HistoryManager
import com.myscript.iink.IOffscreenEditorListener
import com.myscript.iink.IOffscreenGestureHandler
import com.myscript.iink.ItemIdCombinationModifier
import com.myscript.iink.ItemIdHelper
import com.myscript.iink.MimeType
import com.myscript.iink.OffscreenEditor
import com.myscript.iink.OffscreenGestureAction
import com.myscript.iink.PointerEvent
import com.myscript.iink.PointerEventType
import com.myscript.iink.refinement.InkApplication
import com.myscript.iink.refinement.data.InkRepository
import com.myscript.iink.refinement.data.InkRepositoryImpl
import com.myscript.iink.refinement.ink.serialization.jiix.BoundingBox
import com.myscript.iink.refinement.ink.serialization.jiix.RecognitionRoot
import com.myscript.iink.refinement.ink.serialization.jiix.SolverRoot
import com.myscript.iink.refinement.ink.serialization.jiix.toScreenCoordinates
import com.myscript.iink.refinement.ink.serialization.json
import com.myscript.iink.refinement.ink.serialization.parseJson
import com.myscript.iink.refinement.util.DisplayMetricsConverter
import com.myscript.iink.refinement.util.autoCloseable
import com.myscript.iink.uireferenceimplementation.FontMetricsProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

enum class BlockType {
    TEXT,
    MATH,
    SOLVING
}

data class Stroke(
    val points: List<PointF>
)

data class RecognitionItem(
    val text: String,
    val type: BlockType,
    val boundingBox: BoundingBox?,
    val strokes: List<Stroke> = emptyList()
)

data class RecognitionFeedback(
    val isVisible: Boolean = false,
    val items: List<RecognitionItem> = emptyList()
)

data class EditorHistoryState(
        val canUndo: Boolean = false,
        val canRedo: Boolean = false
)

/** The application strokes that an undo or a redo has just removed from, or restored to, the model. */
data class HistoryChange(
        val removedStrokeIds: Set<String> = emptySet(),
        val restoredStrokeIds: Set<String> = emptySet()
) {
    operator fun plus(other: HistoryChange) = HistoryChange(
            removedStrokeIds = removedStrokeIds + other.removedStrokeIds - other.restoredStrokeIds,
            restoredStrokeIds = restoredStrokeIds + other.restoredStrokeIds - other.removedStrokeIds
    )
}

/**
 * ViewModel responsible for maintaining the state of the OffScreenInteractivity demo application.
 *
 * This ViewModel is designed to interact with the iink engine, manage offscreen editing, process ink gestures,
 * handle ink recognition, and keep the link & mapping between the application ink model and iink's model
 */
class InkViewModel(
    private val repository: InkRepository,
    private val engine: Engine?,
    private val dataDir: File,
    private val editorConfiguration: String,
    private val displayMetrics: DisplayMetrics,
    private val workDispatcher: CoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher(),
    private val uiDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
) : ViewModel() {

    private val _strokes: MutableLiveData<List<GoogleInkStroke>> = MutableLiveData(emptyList())
    val strokes: LiveData<List<GoogleInkStroke>>
        get() = _strokes

    // iink owns the history: the application model is rolled back by replaying the changeset that the
    // history manager reports for each undone or redone step.
    private var historyManager by autoCloseable<HistoryManager>()
    private val historyLock = Any()
    // undo() and redo() both mutate the shared historyManager/stepIndices/strokeIdsMapping state, so
    // only one of them may run at a time; see the guard at the top of each function.
    private var historyJob: Job? = null
    // Strokes that left the model, kept so that an undo restores the very same objects, keeping their
    // application id and their refined flag. Keyed by iink item id, which an undo preserves.
    private val removedStrokes: MutableMap<String /* id of iink stroke */, GoogleInkStroke> = mutableMapOf()
    // Index in the iink history stack at the end of each user action, so that one undo reverses one
    // user action even when it produced several iink steps, as loading the ink does.
    private val stepIndices = mutableListOf<Int>()
    private val _editorHistoryState = MutableLiveData(EditorHistoryState())
    val editorHistoryState: LiveData<EditorHistoryState>
        get() = _editorHistoryState
    private val _historyChange = MutableLiveData(HistoryChange())
    val historyChange: LiveData<HistoryChange>
        get() = _historyChange

    // The iinkModel and recognitionFeedback are straightforward methods for debugging and showcasing, providing visual representation for easier understanding.
    // While this is not the method your app should use to display recognition, it can provide a starting point or guide on how to accomplish this.
    private val _recognitionFeedback: MutableLiveData<RecognitionFeedback> = MutableLiveData(RecognitionFeedback())
    val recognitionFeedback: LiveData<RecognitionFeedback>
        get() = _recognitionFeedback

    private val _iinkModel: MutableLiveData<String> = MutableLiveData(EMPTY_HTML)
    val iinkModel: LiveData<String>
        get() = _iinkModel

    private val _iinkJIIX: MutableLiveData<String> = MutableLiveData()
    val iinkJIIX: LiveData<String>
        get() = _iinkJIIX

    var fullJIIX = ""

    var offscreenEditor by autoCloseable<OffscreenEditor>()
    private var currentPart by autoCloseable<ContentPart>()

    // Through the use of itemIdHelper and strokeIdsMapping, we aim to underscore the importance of maintaining a connection between your application's stroke model and the one used by iink.
    // ItemIdHelper facilitates the handling of item ids such as strokes & partial strokes that are associated with the offscreen editor.
    // If you wish to reflect updates from the editor's strokes in your application's strokes, maintaining a mapping will facilitate this process.
    var itemIdHelper by autoCloseable<ItemIdHelper>()

    // This function converts stroke points from pixels, which are used in device coordinates,
    // to millimeters, which are used in offscreen editor coordinates, and it can perform this conversion in reverse as well.
    private var converter: DisplayMetricsConverter = DisplayMetricsConverter(displayMetrics)
    // Maps the data model IDs of the iink offscreen editor to the data model IDs of the application.
    val strokeIdsMapping: MutableMap<String /* id of iink stroke */, String /* id of app stroke */> = mutableMapOf()

    val contentFile: File
        get() = File(dataDir, "OffscreenEditor.iink")

    private var offScreenGestureHandler: IOffscreenGestureHandler? = object : IOffscreenGestureHandler {
        override fun onUnderline(
            editor: OffscreenEditor,
            gestureStrokeId: String,
            itemIds: Array<out String>
        ): OffscreenGestureAction {
            Log.d(TAG, "IOffscreenGestureHandler onUnderline gesture detected")
            return OffscreenGestureAction.ADD_STROKE
        }

        override fun onSurround(
            editor: OffscreenEditor,
            gestureStrokeId: String,
            itemIds: Array<out String>
        ): OffscreenGestureAction {
            Log.d(TAG, "IOffscreenGestureHandler onSurround gesture detected")
            return OffscreenGestureAction.ADD_STROKE
        }

        override fun onJoin(
            editor: OffscreenEditor,
            gestureStrokeId: String,
            before: Array<out String>,
            after: Array<out String>
        ): OffscreenGestureAction {
            Log.d(TAG, "IOffscreenGestureHandler onJoin gesture detected")
            return OffscreenGestureAction.ADD_STROKE
        }

        override fun onInsert(
            editor: OffscreenEditor,
            gestureStrokeId: String,
            before: Array<out String>,
            after: Array<out String>
        ): OffscreenGestureAction {
            Log.d(TAG, "IOffscreenGestureHandler onInsert gesture detected")
            return OffscreenGestureAction.ADD_STROKE
        }

        override fun onStrikethrough(
            editor: OffscreenEditor,
            gestureStrokeId: String,
            itemIds: Array<out String>
        ): OffscreenGestureAction {
            Log.d(TAG, "IOffscreenGestureHandler onStrikethrough gesture detected")
            val itemIdHelper = itemIdHelper ?: return OffscreenGestureAction.ADD_STROKE

            viewModelScope.launch(uiDispatcher) {
                val remainingStrokes = _strokes.value?.toMutableList() ?: mutableListOf()

                // With workDispatcher, this snippet below will not be processed in parallel but rather one at a time.
                // This is especially useful when you want to ensure that tasks are executed in a specific order,
                // or when tasks have side-effects that must be isolated to a single thread.
                withContext(workDispatcher) {
                    // ItemIds may refer to partial strokes, retrieve the corresponding full strokes ids
                    val fullStrokeIds = itemIds.map(itemIdHelper::getFullItemId)

                    // The gesture stroke is erased along with the struck strokes, in the same editor
                    // operation, so that undoing the gesture restores both: undoing a strike-through
                    // usually means the gesture recognizer got it wrong, and the user expects their
                    // stroke back as ordinary ink.
                    val strokeIdsToErase = (fullStrokeIds + gestureStrokeId).distinct()

                    // Erase them in your application
                    remainingStrokes.removeAll(retireStrokes(strokeIdsToErase, remainingStrokes.toList()))

                    // Erase them in offscreen editor
                    offscreenEditor?.erase(strokeIdsToErase.toTypedArray())
                }
                _strokes.value = remainingStrokes
                recordHistoryStep()
            }
            // Keep the gesture stroke (gestureStrokeId) in offscreen editor: it is erased above, so an
            // undo brings it back as a normal stroke.
            return OffscreenGestureAction.ADD_STROKE
        }

        override fun onScratch(
            editor: OffscreenEditor,
            gestureStrokeId: String,
            itemIds: Array<out String>
        ): OffscreenGestureAction {
            val itemIdHelper = itemIdHelper ?: return OffscreenGestureAction.ADD_STROKE

            viewModelScope.launch(uiDispatcher) {
                val remainingStrokes = _strokes.value?.toMutableList() ?: mutableListOf()

                withContext(workDispatcher) {
                    val displayMetrics = displayMetrics ?: return@withContext
                    // Retrieve the full stroke ids
                    val fullItemIds = itemIds.map { itemId ->
                        if (itemIdHelper.isPartialItem(itemId))
                            itemIdHelper.getFullItemId(itemId)
                        else
                            itemId
                    }.toTypedArray()

                    // Compute the difference between full strokes and erased partial strokes to get remaining item ids
                    val remainingItemIds = itemIdHelper.combine(fullItemIds, itemIds, ItemIdCombinationModifier.DIFFERENCE)

                    // Retrieve the points for remaining item ids
                    val remainingItemEvents = remainingItemIds.map { remainingItemId ->
                        itemIdHelper.getPointsForItemId(remainingItemId).toList()
                    }

                    // The gesture stroke goes away with the scratched strokes, in the same editor
                    // operation, so that undoing the gesture restores both: undoing a scratch usually
                    // means the gesture recognizer got it wrong, and the user expects their stroke back
                    // as ordinary ink.
                    val itemIdsToErase = (fullItemIds.toList() + gestureStrokeId).distinct().toTypedArray()

                    // If remaining items exist, replace strokes, else erase strokes
                    val newItemIds = if (remainingItemEvents.isNotEmpty()) {
                        offscreenEditor?.replaceStrokes(
                            itemIdsToErase,
                            remainingItemEvents.flatten().toTypedArray()
                        )
                    } else {
                        offscreenEditor?.erase(itemIdsToErase)
                        emptyArray()
                    }

                    // Erase the scratched strokes and the gesture stroke in your application
                    remainingStrokes.removeAll(retireStrokes(itemIdsToErase.toList(), remainingStrokes.toList()))

                    // Convert remaining events to brushes and map to remaining item ids
                    val brushes = remainingItemEvents.map { pointerEvents -> GoogleInkStroke.fromPointerEvents(pointerEvents, displayMetrics) }
                    newItemIds?.zip(brushes)?.forEach { (iinkStrokeId, brush) ->
                        strokeIdsMapping[iinkStrokeId] = brush.id
                    }

                    // Add back the remaining strokes
                    remainingStrokes.addAll(brushes)
                }
                _strokes.value = remainingStrokes
                recordHistoryStep()
            }
            // Keep the gesture stroke (gestureStrokeId) in offscreen editor: it is erased above, so an
            // undo brings it back as a normal stroke.
            return OffscreenGestureAction.ADD_STROKE
        }
    }

    private val offScreenEditorListener: IOffscreenEditorListener = object : IOffscreenEditorListener {
        override fun partChanged(editor: OffscreenEditor) {
            // no-op
        }

        // This method is triggered when the content in the editor changes.
        // It could be due to new strokes added, existing strokes updated or deleted etc.
        // The blockIds parameter contains the ids of the blocks that were changed.
        override fun contentChanged(editor: OffscreenEditor, blockIds: Array<out String>) {
            viewModelScope.launch(uiDispatcher) {
                val htmlExport = withContext(defaultDispatcher) {
                    offscreenEditor?.export_(emptyArray(), MimeType.HTML)
                }

                _iinkModel.value = htmlExport ?: EMPTY_HTML

                // Export the content as JIIX (JSON format that describes the recognition result).
                // The computation is offloaded to a CPU bounded dispatcher as it may be a potentially long-running operation.
                val exportedData = withContext(defaultDispatcher) {
                    offscreenEditor?.export_(emptyArray(), MimeType.JIIX)
                }
                // Parse the exported JIIX content and map it to a list of words that are displayed on the screen.
                // If the exportedData is null, an empty list is used instead.
                _recognitionFeedback.value = _recognitionFeedback.value?.copy(items = withContext(defaultDispatcher) {
                    if (exportedData == null) {
                        emptyList()
                    } else {
                        val recognitionRoot = Gson().fromJson(exportedData, RecognitionRoot::class.java)

                        // Filter out elements that are null or contain any null list of words
                        val recognitionResult = mutableListOf<RecognitionItem>()

                        recognitionRoot.elements?.forEach { element ->
                            if (element.expressions != null) {

                                val isSolvable = try {
                                    offscreenEditor?.mathSolverController?.getAvailableActions(element.id)?.contains("numerical-computation") == true
                                } catch (e: IllegalArgumentException) {
                                    false
                                }

                                // If possible, get solver output and strokes.
                                if (isSolvable) {
                                    val solverJIIX = offscreenEditor?.mathSolverController?.getActionOutput(element.id, "numerical-computation", MimeType.JIIX, engine?.createParameterSet()?.apply {
                                        setBoolean("export.jiix.strokes", true)
                                        setStringArray("math.solver.numerical-computation", arrayOf("at-right-of-equal-sign"))
                                        setBoolean("math.solver.enable-syntactic-correction", false)
                                        setBoolean("math.solver.display-implicit-multiply", false)
                                    })

                                    val solverRoot = Gson().fromJson(solverJIIX, SolverRoot::class.java)
                                    if (solverRoot.type == "Math") {
                                        solverRoot.expressions?.forEach { expression ->
                                            expression.operands?.forEach { operand ->
                                                if (operand.solverOutput) {
                                                    val strokes = mutableListOf<Stroke>()
                                                    operand.items?.forEach loop@{ item ->
                                                        val xPoints = item.X ?: return@loop
                                                        val yPoints = item.Y ?: return@loop
                                                        val converter = converter ?: return@loop

                                                        val points = mutableListOf<PointF>()
                                                        for (index in xPoints.indices) {
                                                        points.add(PointF(
                                                                converter.x_mm2px(xPoints[index]),
                                                                converter.y_mm2px(yPoints[index])))
                                                        }
                                                        strokes.add(Stroke(points))
                                                    }

                                                recognitionResult.add(
                                                    RecognitionItem(
                                                        text = operand.label ?: "",
                                                        type = BlockType.SOLVING,
                                                        boundingBox = operand.boundingBox?.toScreenCoordinates(converter),
                                                        strokes = strokes
                                                    )
                                                )
                                                }
                                            }
                                        }
                                    }
                                }

                            recognitionResult.add(RecognitionItem(
                                text = "",
                                type = BlockType.MATH,
                                boundingBox = element.boundingBox.toScreenCoordinates(converter)
                            ))
                            }
                            if (element.words != null) {
                            recognitionResult.addAll(
                                element.words.map { word ->
                                    RecognitionItem(
                                        text = word.label ?: "",
                                        type = BlockType.TEXT,
                                        boundingBox = word.boundingBox?.toScreenCoordinates(converter)
                                    )
                                }
                            )
                            }
                        }

                        recognitionResult
                    }
                })

                _iinkJIIX.value = withContext(defaultDispatcher) {
                    val engine = engine ?: return@withContext ""

                    offscreenEditor?.export_(emptyArray(), MimeType.JIIX, engine.createParameterSet().apply {
                        setBoolean("export.jiix.strokes", false)
                        setBoolean("export.jiix.bounding-box", false)
                        setBoolean("export.jiix.glyphs", false)
                        setBoolean("export.jiix.primitives", false)
                        setBoolean("export.jiix.text.chars", false)
                        setBoolean("export.jiix.text.words", false)

                    })
                } ?: ""

                fullJIIX = withContext(defaultDispatcher) {
                    offscreenEditor?.export_(emptyArray(), MimeType.JIIX, engine?.createParameterSet())
                }  ?: ""

            }
        }

        override fun onError(editor: OffscreenEditor, blockId: String, err: EditorError, message: String) {
            Log.e(TAG, "IOffscreenEditorListener error (${err.name}): $message")
        }
    }

    init {
        val engine = requireNotNull(engine)

        dataDir.mkdirs()

        val scaleX = 25.4 / displayMetrics.xdpi
        val scaleY = 25.4 / displayMetrics.ydpi
        offscreenEditor = engine.createOffscreenEditor(scaleX.toFloat(), scaleY.toFloat())
        offscreenEditor?.let { editor ->
            itemIdHelper = engine.createItemIdHelper(editor)
            // The editor returns a new wrapper on each call, all sharing the same native object.
            historyManager = editor.historyManager
            // Enable text and gestures recognition
            val configuration = editor.configuration
            configuration.inject(editorConfiguration)
            editor.addListener(offScreenEditorListener)
            editor.setGestureHandler(offScreenGestureHandler)
        }

        // Create a package with a new part
        viewModelScope.launch(uiDispatcher) {
            currentPart = withContext(ioDispatcher) {
                try {
                    if (contentFile.exists()) {
                        loadInk()
                        engine.openPackage(contentFile).use { contentPackage ->
                            contentPackage.getPart(0)
                        }
                    } else {
                        engine.createPackage(contentFile).use { contentPackage ->
                            contentPackage.createPart("Raw Content")
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error while retrieving ContentPart", e)
                    null
                }
            }
            offscreenEditor?.part = currentPart
        }
    }

    /** The current position in the iink history stack, or null while the editor has no part yet. */
    private fun historyStackIndex(): Int? = try {
        historyManager?.undoRedoStackIndex
    } catch (_: IllegalStateException) {
        null
    }

    /** Records the iink steps produced by the user action that just completed as one undoable action. */
    private fun recordHistoryStep() {
        val index = historyStackIndex() ?: return
        synchronized(historyLock) {
            // A new action drops whatever could have been redone.
            stepIndices.removeAll { it >= index }
            stepIndices += index
        }
        publishHistoryState()
    }

    /** Forgets the history: the model as it stands becomes the floor of the undo stack. */
    private fun resetHistory() {
        val index = historyStackIndex()
        synchronized(historyLock) {
            stepIndices.clear()
            removedStrokes.clear()
            if (index != null) stepIndices += index
        }
        publishHistoryState()
    }

    private fun publishHistoryState() {
        val historyManager = historyManager
        val index = historyStackIndex()
        val state = if (historyManager == null || index == null) {
            EditorHistoryState()
        } else {
            synchronized(historyLock) {
                EditorHistoryState(
                        canUndo = historyManager.possibleUndoCount > 0 && stepIndices.any { it < index },
                        canRedo = historyManager.possibleRedoCount > 0 && stepIndices.any { it > index }
                )
            }
        }
        _editorHistoryState.postValue(state)
    }

    /**
     * Parks the strokes matching [iinkItemIds] before an operation removes them, so that undoing that
     * operation restores the very same objects instead of look-alikes rebuilt from their geometry.
     */
    private fun retireStrokes(iinkItemIds: Collection<String>, strokes: List<GoogleInkStroke>): List<GoogleInkStroke> {
        val retiredStrokes = mutableListOf<GoogleInkStroke>()
        synchronized(historyLock) {
            iinkItemIds.forEach { iinkItemId ->
                val appStrokeId = strokeIdsMapping.remove(iinkItemId) ?: return@forEach
                strokes.firstOrNull { it.id == appStrokeId }?.let { stroke ->
                    removedStrokes[iinkItemId] = stroke
                    retiredStrokes += stroke
                }
            }
        }
        return retiredStrokes
    }

    /**
     * Mirrors one history step onto the application model. The operations of an undo changeset are
     * already inverted by iink, so both directions are applied the same way.
     */
    private fun applyChangeset(
            strokes: List<GoogleInkStroke>,
            operations: Array<ChangesetOperation>
    ): Pair<List<GoogleInkStroke>, HistoryChange> {
        var updatedStrokes = strokes
        val removedStrokeIds = mutableSetOf<String>()
        val restoredStrokeIds = mutableSetOf<String>()

        synchronized(historyLock) {
            operations.forEach { operation ->
                when (operation.type) {
                    ChangesetOperationType.ERASE -> operation.strokeIds.forEach { iinkItemId ->
                        val appStrokeId = strokeIdsMapping.remove(iinkItemId) ?: return@forEach
                        updatedStrokes.firstOrNull { it.id == appStrokeId }?.let { removedStrokes[iinkItemId] = it }
                        updatedStrokes = updatedStrokes.filterNot { it.id == appStrokeId }
                        removedStrokeIds += appStrokeId
                    }

                    ChangesetOperationType.ADD -> operation.strokeIds.forEach { iinkItemId ->
                        val stroke = removedStrokes.remove(iinkItemId) ?: rebuildStroke(iinkItemId) ?: return@forEach
                        strokeIdsMapping[iinkItemId] = stroke.id
                        updatedStrokes = updatedStrokes + stroke
                        restoredStrokeIds += stroke.id
                    }

                    // This demo neither transforms items nor changes their type.
                    ChangesetOperationType.TRANSFORM, ChangesetOperationType.SET_TYPE -> Unit
                }
            }
        }

        return updatedStrokes to HistoryChange(removedStrokeIds, restoredStrokeIds)
    }

    /**
     * Rebuilds a stroke for an item the application does not know about anymore. The points are
     * expressed in the editor input unit, which is the pixel here since the editor is created with a
     * 25.4 / dpi scale, hence no conversion. The refined flag cannot be recovered.
     */
    private fun rebuildStroke(iinkItemId: String): GoogleInkStroke? {
        val itemIdHelper = itemIdHelper ?: return null
        return try {
            val pointerEvents = itemIdHelper.getPointsForItemId(iinkItemId).toList()
            if (pointerEvents.isEmpty()) null
            else GoogleInkStroke.fromPointerEvents(pointerEvents, displayMetrics, refined = false, convertToPx = false)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot rebuild the geometry of item $iinkItemId", e)
            null
        }
    }

    fun undo() {
        if (historyJob?.isActive == true) return
        historyJob = viewModelScope.launch(workDispatcher) {
            val historyManager = historyManager ?: return@launch
            var index = historyStackIndex() ?: return@launch
            val target = synchronized(historyLock) { stepIndices.lastOrNull { it < index } } ?: return@launch

            var strokes = withContext(uiDispatcher) { _strokes.value ?: emptyList() }
            var change = HistoryChange()

            while (index > target && historyManager.possibleUndoCount > 0) {
                val operations = historyManager.getUndoChangesetTo(historyManager.getUndoRedoIdAt(index - 1))
                historyManager.undo()
                offscreenEditor?.waitForIdle()
                index--
                // The step has been purged from the history: stop rather than spin.
                if (operations.isEmpty()) break
                val (updatedStrokes, stepChange) = applyChangeset(strokes, operations)
                strokes = updatedStrokes
                change += stepChange
            }

            publishModel(strokes, change)
        }
    }

    fun redo() {
        if (historyJob?.isActive == true) return
        historyJob = viewModelScope.launch(workDispatcher) {
            val historyManager = historyManager ?: return@launch
            var index = historyStackIndex() ?: return@launch
            val target = synchronized(historyLock) { stepIndices.firstOrNull { it > index } } ?: return@launch

            var strokes = withContext(uiDispatcher) { _strokes.value ?: emptyList() }
            var change = HistoryChange()

            while (index < target && historyManager.possibleRedoCount > 0) {
                val operations = historyManager.getRedoChangesetFrom(historyManager.getUndoRedoIdAt(index))
                historyManager.redo()
                offscreenEditor?.waitForIdle()
                index++
                if (operations.isEmpty()) break
                val (updatedStrokes, stepChange) = applyChangeset(strokes, operations)
                strokes = updatedStrokes
                change += stepChange
            }

            publishModel(strokes, change)
        }
    }

    private suspend fun publishModel(strokes: List<GoogleInkStroke>, change: HistoryChange) {
        withContext(uiDispatcher) {
            _strokes.value = strokes
            _historyChange.value = change
        }
        publishHistoryState()
    }

    fun clearInk() {
        viewModelScope.launch(uiDispatcher) {
            if (_strokes.value?.isEmpty() == true) return@launch

            offscreenEditor?.clear()

            // Park every stroke so that undoing the clear restores them as they were.
            retireStrokes(strokeIdsMapping.keys.toList(), _strokes.value ?: emptyList())
            strokeIdsMapping.clear()

            _strokes.value = emptyList()
            recordHistoryStep()
        }
    }

    fun loadInk() {
        viewModelScope.launch(uiDispatcher) {
            val jsonString = withContext(ioDispatcher) {
                repository.readInkFromFile()
            }

            _strokes.value = if (jsonString != null) {
                val strokes = parseJson(jsonString)
                offscreenEditor?.clear()
                strokeIdsMapping.clear()

                val pointerEvents = withContext(defaultDispatcher) {
                    strokes.flatMap { stroke ->
                        stroke.toPointerEvents()
                    }.toTypedArray()
                }

                // OffscreenEditor requires a non empty array
                if (pointerEvents.isNotEmpty()) {
                    val addedStrokes = offscreenEditor?.addStrokes(pointerEvents, false)
                    if (addedStrokes != null) {
                        strokes.forEachIndexed { index, brush ->
                            if (index in addedStrokes.indices) {
                                strokeIdsMapping[addedStrokes[index]] = brush.id
                            }
                        }
                    }
                }
                strokes
            } else {
                offscreenEditor?.clear()
                strokeIdsMapping.clear()
                emptyList()
            }

            // Replaying the saved ink is not undoable: it is the floor of the session history.
            resetHistory()
        }
    }

    fun exportStrokesToTempFile(iinkStrokeIds: Collection<String>): File? {
        val engine = engine ?: return null
        val itemIdHelper = itemIdHelper ?: return null
        val displayMetrics = displayMetrics

        val pointerEvents = iinkStrokeIds.flatMap { id ->
            itemIdHelper.getPointsForItemId(id).toList()
        }.toTypedArray()

        if (pointerEvents.isEmpty()) return null

        val inkForProfileDirectory = File(dataDir, "inkForProfile").also { inkDirectory ->
            inkDirectory.mkdirs()
            if (inkDirectory.exists()) {
                inkDirectory.listFiles()
                    ?.filter { it.extension == "" }
                    ?.sortedByDescending { it.lastModified() }
                    ?.drop(9)
                    ?.forEach { it.delete() }
            }
        }

        val tempFile = File(inkForProfileDirectory, "profile_temp${UUID.randomUUID()}.iink")

        engine.createPackage(tempFile).use { pkg ->
            val part = pkg.createPart("Raw Content")

            val renderer = engine.createRenderer(displayMetrics.xdpi, displayMetrics.ydpi, null).apply {
                setViewOffset(0.0f, 0.0f)
                viewScale = 1.0f
            }

            // Create the editor
            val tempEditor = engine.createEditor(renderer, engine.createToolController()).apply {
                // The editor requires a font metrics provider and a view size *before* calling setPart()
                val typefaceMap = mutableMapOf<String, Typeface>()
                setFontMetricsProvider(FontMetricsProvider(displayMetrics, typefaceMap))
                setViewSize(displayMetrics.widthPixels, displayMetrics.heightPixels)
                configuration.inject(editorConfiguration)
            }

            try {
                tempEditor.part = part
                tempEditor.clear()
                tempEditor.pointerEvents(pointerEvents, false)
                tempEditor.waitForIdle()
                pkg.save()
            } finally {
                tempEditor.close()
                part.close()
            }
        }

        return tempFile
    }

    fun saveInk(callback: () -> Unit) {
        viewModelScope.launch(uiDispatcher) {
            withContext(ioDispatcher) {
                _strokes.value?.json()?.let { jsonString ->
                    repository.saveInkToFile(jsonString)
                }
                engine?.openPackage(contentFile).use { contentPackage ->
                    contentPackage?.save()
                }
            }
            callback.invoke()
        }
    }

    fun toggleRecognition(isVisible: Boolean) {
        viewModelScope.launch(uiDispatcher) {
            _recognitionFeedback.value = _recognitionFeedback.value?.copy(isVisible = isVisible)
        }
    }

    fun addStroke(stroke: GoogleInkStroke) {
        viewModelScope.launch(uiDispatcher) {
            _strokes.also { it.value = it.value?.plus(stroke) }
            val pointerEvents = stroke.toPointerEvents().toTypedArray()

            offscreenEditor?.addStrokes(pointerEvents, true)?.forEach { strokeId ->
                strokeIdsMapping[strokeId] = stroke.id
            }

            recordHistoryStep()
        }
    }

    fun List<PointerEvent>.splitAtPenDown(): List<List<PointerEvent>> =
        fold(mutableListOf<MutableList<PointerEvent>>()) { acc, event ->
            if (event.eventType == PointerEventType.DOWN) acc.add(mutableListOf())
            acc.lastOrNull()?.add(event)
            acc
        }

    fun replaceStrokes(pointerEvents: List<PointerEvent>, itemIdsToReplace: List<String>, onBeforeUpdate: ((Set<String>) -> Unit)? = null): List<String> {
        val pointerEventList = pointerEvents.splitAtPenDown()
        val googleInkStrokesToAdd = pointerEventList.map { pointerEvents -> GoogleInkStroke.fromPointerEvents(pointerEvents, displayMetrics, refined = true) }

        viewModelScope.launch(uiDispatcher) {
            val googleInkStrokesToRemove = strokeIdsMapping.filter { it.key in itemIdsToReplace }.map { it.value }

            val newStrokes = (_strokes.value?.toMutableList()?.filter { it.id !in googleInkStrokesToRemove }?: listOf()) + googleInkStrokesToAdd

            val pxPointerEvents = pointerEvents.map {
                PointerEvent(it.eventType, converter.x_mm2px(it.x), converter.y_mm2px(it.y), it.t, it.f, it.pointerType, it.pointerId)
            }

            // Park the refined away strokes so that undoing the refinement restores them as they were.
            retireStrokes(itemIdsToReplace, _strokes.value ?: emptyList())

            offscreenEditor?.replaceStrokes(itemIdsToReplace.toTypedArray(), pxPointerEvents.toTypedArray())?.asIterable()?.forEachIndexed { index, strokeId ->
                strokeIdsMapping[strokeId] = googleInkStrokesToAdd[index].id
            }

            onBeforeUpdate?.invoke(googleInkStrokesToAdd.map { it.id }.toSet())
            _strokes.value = newStrokes
            // A replace is a single iink step, so the whole refinement is undone in one go.
            recordHistoryStep()
        }
        return googleInkStrokesToAdd.map { it.id }
    }

    @VisibleForTesting
    public override fun onCleared() {
        super.onCleared()
        currentPart = null
        offScreenGestureHandler = null
        historyManager = null
        itemIdHelper = null
        offscreenEditor = null
    }

    companion object {
        private const val TAG = "InkViewModel"
        private const val EMPTY_HTML = """<!DOCTYPE html><html>
<head>
  <title>iink model</title>
</head>
<body>
</body>
</html>"""

        val Factory = viewModelFactory {
            initializer {
                val application = checkNotNull(this[APPLICATION_KEY])
                val engine = checkNotNull((application as InkApplication).engine)

                val config = application.assets.open("part_conf.json").bufferedReader().use { it.readText() }
                InkViewModel(InkRepositoryImpl(application.filesDir), engine, application.filesDir, config, application.resources.displayMetrics)
            }
        }
    }
}
