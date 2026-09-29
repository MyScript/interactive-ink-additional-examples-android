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
import com.myscript.iink.ContentPart
import com.myscript.iink.EditorError
import com.myscript.iink.Engine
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

enum class EditorHistoryAction {
    ADD,
    REMOVE,
    REPLACE
}

data class EditorHistoryItem(
    val editorHistoryAction: EditorHistoryAction,
    val addedStrokes: List<GoogleInkStroke> = listOf(),
    val removedStrokes: List<GoogleInkStroke> = listOf(),
    val iinkHistoryId: String
)

data class EditorHistoryState(
    val canUndo: Boolean = false,
    val canRedo: Boolean = false
)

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

    private val undoRedoStack = mutableListOf<List<EditorHistoryItem>>()
    private var undoRedoIndex = 0
    private val strokeIdsMappingDeleted: MutableMap<String /* id of iink stroke */, String /* id of app stroke */> = mutableMapOf()
    private val _editorHistoryState = MutableLiveData(EditorHistoryState())
    val editorHistoryState: LiveData<EditorHistoryState>
        get() = _editorHistoryState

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
                val strokesToRemove = mutableListOf<GoogleInkStroke>()

                // With workDispatcher, this snippet below will not be processed in parallel but rather one at a time.
                // This is especially useful when you want to ensure that tasks are executed in a specific order,
                // or when tasks have side-effects that must be isolated to a single thread.
                withContext(workDispatcher) {
                    // ItemIds may refer to partial strokes, retrieve the corresponding full strokes ids
                    val fullStrokeIds = itemIds.map(itemIdHelper::getFullItemId)

                    fullStrokeIds.forEach { strokeId ->
                        val appStrokeId = strokeIdsMapping[strokeId]
                        remainingStrokes.firstOrNull { it.id == appStrokeId }?.let { strokeBrush ->
                            strokesToRemove.add(strokeBrush)
                        }
                    }

                    // Erase the gesture stroke (gestureStrokeId) and the erased strokes (fullItemIds) in your application
                    (fullStrokeIds + gestureStrokeId).forEach { strokeId ->
                        strokeIdsMapping.remove(strokeId)?.let { appStrokeId ->
                            strokeIdsMappingDeleted[strokeId] = appStrokeId
                            val strokeBrush = remainingStrokes.firstOrNull { it.id == appStrokeId }
                            remainingStrokes.remove(strokeBrush)
                        }
                    }

                    // Erase the scratched strokes (fullItemIds) in offscreen editor
                    val strokeIdsToErase = (fullStrokeIds - gestureStrokeId).toTypedArray()
                    offscreenEditor?.erase(strokeIdsToErase)
                }
                removeGestureFromUndoRedoStack(gestureStrokeId)
                _editorHistoryState.value = pushRemovedStrokesToUndoRedoStack(strokesToRemove, iinkHistoryId())

                _strokes.value = remainingStrokes
            }
            // Discard the gesture stroke (gestureStrokeId) in offscreen editor
            return OffscreenGestureAction.IGNORE
        }

        override fun onScratch(
            editor: OffscreenEditor,
            gestureStrokeId: String,
            itemIds: Array<out String>
        ): OffscreenGestureAction {
            val itemIdHelper = itemIdHelper ?: return OffscreenGestureAction.ADD_STROKE

            viewModelScope.launch(uiDispatcher) {
                val remainingStrokes = _strokes.value?.toMutableList() ?: mutableListOf()
                val strokesToRemove = mutableListOf<GoogleInkStroke>()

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

                    // If remaining items exist, replace strokes, else erase strokes
                    val newItemIds = if (remainingItemEvents.isNotEmpty()) {
                        offscreenEditor?.replaceStrokes(
                            fullItemIds,
                            remainingItemEvents.flatten().toTypedArray()
                        )
                    } else {
                        offscreenEditor?.erase(fullItemIds)
                        emptyArray()
                    }

                    fullItemIds.forEach { strokeId ->
                        val appStrokeId = strokeIdsMapping[strokeId]
                        remainingStrokes.firstOrNull { it.id == appStrokeId }?.let {
                            strokesToRemove.add(it)
                        }
                    }

                    // Erase the erased strokes and gesture strokes in your application
                    (fullItemIds + gestureStrokeId).forEach { strokeId ->
                        strokeIdsMapping.remove(strokeId)?.let { appStrokeId ->
                            strokeIdsMappingDeleted[strokeId] = appStrokeId
                            val strokeBrush = remainingStrokes.firstOrNull { it.id == appStrokeId }
                            remainingStrokes.remove(strokeBrush)
                        }
                    }

                    // Convert remaining events to brushes and map to remaining item ids
                    val brushes = remainingItemEvents.map { pointerEvents -> GoogleInkStroke.fromPointerEvents(pointerEvents, displayMetrics) }
                    newItemIds?.zip(brushes)?.forEach { (iinkStrokeId, brush) ->
                        strokeIdsMapping[iinkStrokeId] = brush.id
                    }

                    // Add back the remaining strokes
                    remainingStrokes.addAll(brushes)
                }
                removeGestureFromUndoRedoStack(gestureStrokeId)
                _editorHistoryState.value = pushRemovedStrokesToUndoRedoStack(strokesToRemove, iinkHistoryId())

                _strokes.value = remainingStrokes
            }
            return OffscreenGestureAction.IGNORE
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

    private fun pushAddedStrokesToUndoRedoStack(strokes: List<GoogleInkStroke>, iinkHistoryId: String): EditorHistoryState {
        return addToUndoRedoStack(listOf(EditorHistoryItem(EditorHistoryAction.ADD, addedStrokes = strokes, iinkHistoryId = iinkHistoryId)))
    }

    private fun pushRemovedStrokesToUndoRedoStack(strokes: List<GoogleInkStroke>, iinkHistoryId: String): EditorHistoryState {
        return addToUndoRedoStack(listOf(EditorHistoryItem(EditorHistoryAction.REMOVE, removedStrokes = strokes, iinkHistoryId = iinkHistoryId)))
    }

    private fun pushReplacedStrokesToUndoRedoStack(strokesToAdd: List<GoogleInkStroke>, strokesToRemove: List<GoogleInkStroke>, iinkHistoryId: String): EditorHistoryState {
        return addToUndoRedoStack(listOf(EditorHistoryItem(EditorHistoryAction.REPLACE, strokesToAdd, strokesToRemove, iinkHistoryId)))
    }

    private fun addToUndoRedoStack(editorHistoryItems: List<EditorHistoryItem>): EditorHistoryState {
        synchronized(undoRedoStack) {
            if (undoRedoStack.isNotEmpty()) {
                for (i in (undoRedoStack.size - 1).downTo(undoRedoIndex)) {
                    undoRedoStack.removeAt(i)
                }
            }
            undoRedoStack.add(undoRedoIndex++, editorHistoryItems)

            return EditorHistoryState(
                canUndo = undoRedoIndex > 0,
                canRedo = undoRedoIndex < undoRedoStack.size
            )
        }
    }

    private fun addStrokesForUndoRedo(initialStrokes: List<GoogleInkStroke>, strokesToAdd: List<GoogleInkStroke>): List<GoogleInkStroke> {
        strokesToAdd.map(GoogleInkStroke::id).forEach { appStrokeId ->
            strokeIdsMappingDeleted.entries.firstOrNull { entry ->
                entry.value == appStrokeId
            }?.key?.also { id ->
                strokeIdsMapping[id] = appStrokeId
                strokeIdsMappingDeleted.remove(id)
            }
        }

        return initialStrokes + strokesToAdd
    }

    private fun removeStrokesForUndoRedo(initialStrokes: List<GoogleInkStroke>, strokesToRemove: List<GoogleInkStroke>): List<GoogleInkStroke> {
        val strokeIdsToRemove = strokesToRemove.map(GoogleInkStroke::id)

        strokeIdsToRemove.forEach { id ->
            strokeIdsMapping.remove(id)?.let { appStrokeId ->
                strokeIdsMappingDeleted[id] = appStrokeId
            }
        }

        return initialStrokes.filter {
            it.id !in strokeIdsToRemove
        }
    }

    private fun clearUndoRedoStack(): EditorHistoryState {
        synchronized(undoRedoStack) {
            undoRedoStack.clear()
            undoRedoIndex = 0
            return EditorHistoryState()
        }
    }

    private fun removeGestureFromUndoRedoStack(gestureId: String): EditorHistoryState {
        synchronized(undoRedoStack) {
            run gestureFinder@{
                undoRedoStack.asReversed().forEach { historyItems ->
                    historyItems.forEach { item ->
                        if (item.addedStrokes.any { it.id == gestureId }) {
                            undoRedoStack.remove(historyItems)
                            return@gestureFinder
                        }
                    }
                }
            }

            --undoRedoIndex
            return EditorHistoryState(
                canUndo = undoRedoIndex > 0,
                canRedo = undoRedoIndex < undoRedoStack.size
            )
        }
    }

    fun undo() {
        viewModelScope.launch(uiDispatcher) {
            if (undoRedoIndex == 0 || undoRedoStack.isEmpty()) return@launch

            val undoItems = synchronized(undoRedoStack){
                undoRedoStack[--undoRedoIndex]
            }
            undoItems.forEach { item ->
                val initialStrokes = strokes.value ?: emptyList()
                _strokes.value = when (item.editorHistoryAction) {
                    EditorHistoryAction.ADD -> removeStrokesForUndoRedo(initialStrokes, item.addedStrokes)
                    EditorHistoryAction.REMOVE -> addStrokesForUndoRedo(initialStrokes, item.removedStrokes)
                    EditorHistoryAction.REPLACE -> {
                        val updatedStrokes = removeStrokesForUndoRedo(initialStrokes, item.addedStrokes)
                        addStrokesForUndoRedo(updatedStrokes, item.removedStrokes)
                    }
                }

                var continueUndoing = true
                do {
                    continueUndoing = iinkHistoryId() != item.iinkHistoryId
                    offscreenEditor?.historyManager?.undo()
                } while (continueUndoing)
            }

            _editorHistoryState.value = EditorHistoryState(
                canUndo = undoRedoIndex > 0,
                canRedo = undoRedoIndex < undoRedoStack.size
            )
        }
    }

    fun redo() {
        viewModelScope.launch(uiDispatcher) {
            if (undoRedoIndex == undoRedoStack.size || undoRedoStack.isEmpty()) return@launch

            val redoItems = synchronized(undoRedoStack) {
                undoRedoStack[undoRedoIndex++]
            }
            redoItems.forEach { item ->
                val initialStrokes = strokes.value ?: emptyList()
                _strokes.value = when (item.editorHistoryAction) {
                    EditorHistoryAction.ADD -> addStrokesForUndoRedo(initialStrokes, item.addedStrokes)
                    EditorHistoryAction.REMOVE -> removeStrokesForUndoRedo(initialStrokes, item.removedStrokes)
                    EditorHistoryAction.REPLACE -> {
                        val updatedStrokes = removeStrokesForUndoRedo(initialStrokes, item.removedStrokes)
                        addStrokesForUndoRedo(updatedStrokes, item.addedStrokes)
                    }
                }

                do {
                    offscreenEditor?.historyManager?.redo()
                } while (iinkHistoryId() != item.iinkHistoryId)
            }

            _editorHistoryState.value = EditorHistoryState(
                canUndo = undoRedoIndex > 0,
                canRedo = undoRedoIndex < undoRedoStack.size
            )
        }
    }

    fun clearInk() {
        viewModelScope.launch(uiDispatcher) {
            if (_strokes.value?.isEmpty() == true) return@launch

            offscreenEditor?.clear()

            strokeIdsMappingDeleted.putAll(strokeIdsMapping)
            strokeIdsMapping.clear()

            _editorHistoryState.value = pushRemovedStrokesToUndoRedoStack(_strokes.value ?: emptyList(), iinkHistoryId())

            _strokes.value = emptyList()
        }
    }

    fun loadInk() {
        viewModelScope.launch(uiDispatcher) {
            _editorHistoryState.value = clearUndoRedoStack()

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

            _editorHistoryState.value = pushAddedStrokesToUndoRedoStack(listOf(stroke), iinkHistoryId())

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
            val googleInkStrokeIdsToRemove = strokeIdsMapping.filter { it.key in itemIdsToReplace }.map { it.value }
            val googleInkStrokesToRemove = (_strokes.value?.toMutableList()?.filter { it.id in googleInkStrokeIdsToRemove }?: listOf())

            val newStrokes = (_strokes.value?.toMutableList()?.filter { it.id !in googleInkStrokeIdsToRemove }?: listOf()) + googleInkStrokesToAdd

            val pxPointerEvents = pointerEvents.map {
                PointerEvent(it.eventType, converter.x_mm2px(it.x), converter.y_mm2px(it.y), it.t, it.f, it.pointerType, it.pointerId)
            }

            offscreenEditor?.replaceStrokes(itemIdsToReplace.toTypedArray(), pxPointerEvents.toTypedArray())?.asIterable()?.forEachIndexed { index, strokeId ->
                strokeIdsMapping[strokeId] = googleInkStrokesToAdd[index].id
            }

            onBeforeUpdate?.invoke(googleInkStrokesToAdd.map { it.id }.toSet())
            _strokes.value = newStrokes

            _editorHistoryState.value = pushReplacedStrokesToUndoRedoStack(googleInkStrokesToAdd, googleInkStrokesToRemove, iinkHistoryId())
        }
        return googleInkStrokesToAdd.map { it.id }
    }

    private fun iinkHistoryId(): String {
        val historyManager = requireNotNull(offscreenEditor?.historyManager)
        return historyManager.getUndoRedoIdAt(historyManager.undoRedoStackIndex - 1)
    }

    @VisibleForTesting
    public override fun onCleared() {
        super.onCleared()
        currentPart = null
        offScreenGestureHandler = null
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
