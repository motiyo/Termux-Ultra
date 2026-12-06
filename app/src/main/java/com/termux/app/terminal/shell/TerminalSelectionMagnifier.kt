package com.termux.app.terminal.shell

import android.annotation.SuppressLint
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.widget.Scroller
import com.awkoo.libterminal.view.TerminalView
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 从 libterminal 读取选区与渲染度量，放大当前操作的终端行。
 * libterminal 未公开这些接口，应用的 R8 规则已保留库的字段与方法。
 */
@SuppressLint("NewApi") // attach() 在 Android 10 及以上创建实例。
internal class TerminalSelectionMagnifier private constructor(
    private val terminalView: TerminalView
) {
    private val viewClass = TerminalView::class.java
    private val controller = viewClass.field("textSelectionCursorController").get(terminalView)!!
    private val controllerClass = controller.javaClass
    private val isSelectionActive = controllerClass.getMethod("isActive")
    private val getSelectors = controllerClass.getMethod("getSelectors", IntArray::class.java)
    private val renderSelection = controllerClass.getMethod("render")
    private val setSelectionActionMode = controllerClass.getMethod("setSelectionActionMode")
    private val selectionActiveField = controllerClass.field("isSelectingText")
    private val selectionStartTimeField = controllerClass.field("showStartTime")
    private val selectionStartRowField = controllerClass.field("selectionStartRow")
    private val selectionEndRowField = controllerClass.field("selectionEndRow")
    private val selectionStartColField = controllerClass.field("selectionStartCol")
    private val selectionEndColField = controllerClass.field("selectionEndCol")
    // getPointY 是 Kotlin internal 方法，JVM 方法名带有模块名后缀。
    private val getPointY = viewClass.methods.single { it.name.substringBefore('$') == "getPointY" }
    private val scrollbackBy = viewClass.methods.single { it.name.substringBefore('$') == "scrollbackBy" }
    private val getTopRow = viewClass.methods.single { it.name.substringBefore('$') == "getTopRow" }
    private val getEmulator = viewClass.methods.single { it.name.startsWith("getEmulator") }
    // bufferCellAt 返回 value class，JVM 名称还带有类型签名后缀。
    private val bufferCellAt = viewClass.methods.single { it.name.startsWith("bufferCellAt") }
    private val emulatorClass = Class.forName("com.awkoo.libterminal.engine.TerminalEmulator")
    private val emulatorColumnsField = emulatorClass.getField("columns")
    private val emulatorRowsField = emulatorClass.getField("rows")
    private val getScreen = emulatorClass.getMethod("getScreen")
    private val isAlternateBuffer = emulatorClass.getMethod("isAlternateBufferActive")
    private val getSelectedText = emulatorClass.getMethod(
        "getSelectedText", Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
        Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!
    )
    private val setInputPaused = emulatorClass.getMethod("setInputPaused", Boolean::class.javaPrimitiveType!!)
    private val screenClass = Class.forName("com.awkoo.libterminal.engine.buffer.TerminalBuffer")
    private val getHistoryRows = screenClass.getMethod("getActiveTranscriptRows")
    private val snapAlignClass = Class.forName("com.awkoo.libterminal.engine.buffer.SnapAlign")
    private val snapStart = snapAlignClass.getField("Start").get(null)
    private val snapEnd = snapAlignClass.getField("End").get(null)
    private val snapToColumn = screenClass.getMethod(
        "snapToColumn",
        Int::class.javaPrimitiveType!!,
        Int::class.javaPrimitiveType!!,
        snapAlignClass
    )
    private val isCellBlank = screenClass.getMethod(
        "isCellBlank",
        Int::class.javaPrimitiveType!!,
        Int::class.javaPrimitiveType!!
    )
    private val rendererField = viewClass.field("renderer")
    private val lineSpacingField = rendererField.type.getField("fontLineSpacing")
    private val baselineOffsetField = rendererField.type.getField("baselineOffset")
    private val fontWidthField = rendererField.type.getField("fontWidth")
    private val handles = listOf("startHandle", "endHandle").map {
        controllerClass.field(it).get(controller) as View
    }
    private val touchHandler = viewClass.field("touchHandler").get(terminalView)!!
    private val recognizer = touchHandler.javaClass.getMethod("getGestureRecognizer").invoke(touchHandler)!!
    private val gestureListenerField = recognizer.javaClass.field("listener")
    private val originalGestureListener = gestureListenerField.get(recognizer)!!
    private val scrolledWithFingerField = originalGestureListener.javaClass.field("scrolledWithFinger")
    private val libraryScroller = touchHandler.javaClass.getMethod("getScroller").invoke(touchHandler) as Scroller
    private val libraryScrollBy = touchHandler.javaClass.getMethod(
        "scrollBy", Int::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!,
        Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
    )
    private val libraryFling = gestureListenerField.type.getMethod(
        "onFling", MotionEvent::class.java, Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
    )
    private val isScaling = recognizer.javaClass.getMethod("isInProgress")
    private val gestureListener = Proxy.newProxyInstance(
        originalGestureListener.javaClass.classLoader,
        arrayOf(gestureListenerField.type)
    ) { _, method, args ->
        if (method.name == "onScroll" && (isSelectingText() || programScrollGesture) &&
            (args!![0] as MotionEvent).isFromSource(InputDevice.SOURCE_TOUCHSCREEN)
        ) {
            // 主屏滚动本地历史，备用屏交给全屏程序；长按后的移动由触摸路径处理。
            if (!longPressPendingScroll && (args[0] as MotionEvent).pointerCount == 1 &&
                !(isScaling.invoke(recognizer) as Boolean)
            ) scrollSelectionBy(args[2] as Float, args[0] as MotionEvent)
            true
        } else if (method.name == "onFling" && (isSelectingText() || programScrollGesture) &&
            (args!![0] as MotionEvent).isFromSource(InputDevice.SOURCE_TOUCHSCREEN)
        ) {
            if ((args[0] as MotionEvent).pointerCount == 1 &&
                !(isScaling.invoke(recognizer) as Boolean)
            ) flingSelection(args[2] as Float, args[0] as MotionEvent)
            true
        } else if (method.name == "onLongPress") {
            // 在长按回调内直接建立单字选区，不调用库会扩展整词的 show()。
            // 不依赖下一帧或 ACTION_UP/CANCEL 之前是否还能收到绘制回调。
            startSingleCharacterSelection(args!![0] as MotionEvent)
            null
        } else {
            try {
                method.invoke(originalGestureListener, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
    }

    private val density = terminalView.resources.displayMetrics.density
    private val selection = IntArray(4)
    private val visibleRect = Rect()
    private val windowFrame = Rect()
    private val screenLocation = IntArray(2)

    private var magnifier: TerminalSelectionLens? = null
    private var observedTree: ViewTreeObserver? = null
    private var draggedEndpoint: Int? = null
    private var pressX = 0f
    private var pressY = 0f
    private val touchSlop = ViewConfiguration.get(terminalView.context).scaledTouchSlop
    private val selectionScroller = Scroller(terminalView.context)
    private var selectionScrollRemainder = 0f
    private var longPressPendingScroll = false
    private var longPressScrolling = false
    private var longPressScrollY = 0f
    private var programScrollGesture = false
    private var programSelection: ProgramSelection? = null
    private var programTree: ViewTreeObserver? = null

    private data class ProgramSelection(
        val emulator: Any, val screen: Any, val columns: Int, val rows: Int,
        val startColumn: Int, val endColumn: Int, val lines: List<String>
    )

    private val programDrawListener = ViewTreeObserver.OnPreDrawListener {
        try {
            updateProgramSelection()
        } catch (e: Exception) {
            clearProgramSelection()
            Log.w(TAG, "重定位全屏程序选区失败", e)
        }
        true
    }

    private val selectionFling = object : Runnable {
        override fun run() {
            try {
                if (!isSelectingText() || !terminalView.isAttachedToWindow) {
                    stopSelectionFling()
                    return
                }
                if (selectionScroller.computeScrollOffset()) {
                    scrollSelectionRows(selectionScroller.currY - (getTopRow.invoke(terminalView) as Int))
                    if (!selectionScroller.isFinished) terminalView.postOnAnimation(this)
                }
            } catch (e: Exception) {
                stopSelectionFling()
                Log.w(TAG, "滚动终端选区失败", e)
            }
        }
    }

    private val refreshMagnifier = Runnable {
        if (observedTree == null) return@Runnable
        try {
            if (isSelectingText()) {
                showSelectionRow()
            } else {
                // 选区可能被工具栏或窗口焦点变化结束，此时不会再有触摸事件收尾。
                endGesture()
            }
        } catch (e: Exception) {
            Log.w(TAG, "读取终端选区或显示放大镜失败", e)
            endGesture()
        }
    }

    private val drawListener = ViewTreeObserver.OnPreDrawListener {
        try {
            // 选区已经在长按回调内初始化；这里只等待终端提交后刷新镜面。
            observedTree?.let { tree ->
                tree.unregisterFrameCommitCallback(refreshMagnifier)
                tree.registerFrameCommitCallback(refreshMagnifier)
            }
        } catch (e: Exception) {
            Log.w(TAG, "刷新终端放大镜失败", e)
            endGesture()
        }
        true
    }

    private val detachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit

        override fun onViewDetachedFromWindow(v: View) {
            if (v === terminalView) {
                stopSelectionFling()
                stopProgramTracking()
            }
            if (v === terminalView || draggedEndpoint?.let { handles[it] === v } == true) {
                endGesture()
            }
        }
    }

    init {
        terminalView.addOnAttachStateChangeListener(detachListener)
        terminalView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    stopSelectionFling()
                    updateProgramSelection()
                    programScrollGesture = false
                    selectionScrollRemainder = 0f
                    longPressPendingScroll = false
                    longPressScrolling = false
                    endGesture()
                    if (isSelectingText() && event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) {
                        terminalView.parent?.requestDisallowInterceptTouchEvent(true)
                        libraryScroller.abortAnimation()
                    }
                    if (event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) && !isSelectingText()) {
                        pressX = event.x
                        pressY = event.y
                        observeSelection()
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (longPressPendingScroll && (isSelectingText() || programScrollGesture) &&
                        event.pointerCount == 1
                    ) {
                        val distance = longPressScrollY - event.y
                        if (longPressScrolling || abs(distance) > touchSlop) {
                            longPressScrolling = true
                            longPressScrollY = event.y
                            scrollSelectionBy(distance, event)
                        }
                    } else {
                        refreshSelection()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                    longPressPendingScroll = false
                    longPressScrolling = false
                    selectionScrollRemainder = 0f
                    terminalView.parent?.requestDisallowInterceptTouchEvent(false)
                    endGesture()
                }
            }
            false
        }

        handles.forEachIndexed { index, handle ->
            handle.addOnAttachStateChangeListener(detachListener)
            handle.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        stopSelectionFling()
                        freezeProgramSelection()
                        endGesture()
                        draggedEndpoint = index
                        observeSelection()
                        terminalView.invalidate()
                    }
                    MotionEvent.ACTION_MOVE -> refreshSelection()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> endGesture()
                }
                false
            }
        }
        gestureListenerField.set(recognizer, gestureListener)
    }

    private fun isSelectingText() = isSelectionActive.invoke(controller) as Boolean

    private fun stopSelectionFling() {
        terminalView.removeCallbacks(selectionFling)
        selectionScroller.abortAnimation()
        libraryScroller.abortAnimation()
    }

    private fun scrollSelectionBy(distanceY: Float, event: MotionEvent) {
        endGesture()
        scrolledWithFingerField.setBoolean(originalGestureListener, true)
        val lineHeight = lineSpacingField.getInt(rendererField.get(terminalView))
        if (lineHeight <= 0) return
        val distance = selectionScrollRemainder + distanceY
        val rows = (distance / lineHeight).toInt()
        selectionScrollRemainder = distance - rows * lineHeight
        if (rows == 0) return
        val emulator = getEmulator.invoke(terminalView) ?: return
        if (isAlternateBuffer.invoke(emulator) as Boolean) {
            beginProgramScroll(emulator)
            libraryScrollBy.invoke(touchHandler, rows, event.downTime, event.x, event.y)
        } else {
            scrollSelectionRows(rows)
        }
    }

    private fun scrollSelectionRows(rowsDown: Int) {
        val emulator = getEmulator.invoke(terminalView) ?: return
        synchronized(emulator) {
            // 选区使用缓冲区行号；只移动视口，不移动选区，也不解除输出暂停。
            scrollbackBy.invoke(terminalView, -rowsDown)
        }
        renderSelection.invoke(controller)
        terminalView.invalidate()
    }

    private fun flingSelection(velocityY: Float, event: MotionEvent) {
        stopSelectionFling()
        endGesture()
        val emulator = getEmulator.invoke(terminalView) ?: return
        if (isAlternateBuffer.invoke(emulator) as Boolean) {
            beginProgramScroll(emulator)
            libraryFling.invoke(originalGestureListener, event, 0f, velocityY)
            return
        }
        val screen = getScreen.invoke(emulator) ?: return
        val lineHeight = lineSpacingField.getInt(rendererField.get(terminalView))
        if (lineHeight <= 0) return
        selectionScroller.fling(
            0, getTopRow.invoke(terminalView) as Int,
            0, -(velocityY / lineHeight).roundToInt(),
            0, 0, -(getHistoryRows.invoke(screen) as Int), 0
        )
        terminalView.postOnAnimation(selectionFling)
    }

    private fun beginProgramScroll(emulator: Any) {
        programScrollGesture = true
        synchronized(emulator) {
            if (programSelection == null && isSelectingText()) {
                getSelectors.invoke(controller, selection)
                val columns = emulatorColumnsField.getInt(emulator)
                val rows = emulatorRowsField.getInt(emulator)
                if (selection[0] in 0 until rows && selection[1] in selection[0] until rows) {
                    programSelection = ProgramSelection(
                        emulator, getScreen.invoke(emulator)!!, columns, rows, selection[2], selection[3],
                        (selection[0]..selection[1]).map { row ->
                            getSelectedText.invoke(emulator, 0, row, columns - 1, row) as String
                        }
                    )
                    terminalView.viewTreeObserver.let { tree ->
                        tree.addOnPreDrawListener(programDrawListener)
                        programTree = tree
                    }
                } else {
                    clearProgramSelection()
                }
            }
            // 备用屏没有本地历史。先恢复解析程序输出，再发送滚轮/方向键，重绘才会出现。
            setInputPaused.invoke(emulator, false)
        }
        terminalView.invalidate()
    }

    private fun updateProgramSelection() {
        val anchor = programSelection ?: return
        if (!isSelectingText()) {
            stopProgramTracking()
            return
        }
        val emulator = getEmulator.invoke(terminalView) ?: run {
            stopProgramTracking()
            return
        }
        if (emulator !== anchor.emulator) {
            stopProgramTracking()
            return
        }
        synchronized(emulator) {
            if (getScreen.invoke(emulator) !== anchor.screen ||
                emulatorColumnsField.getInt(emulator) != anchor.columns ||
                emulatorRowsField.getInt(emulator) != anchor.rows
            ) {
                clearProgramSelection()
                return
            }
            val lines = List(anchor.rows) { row ->
                getSelectedText.invoke(emulator, 0, row, anchor.columns - 1, row) as String
            }
            val matches = (0..anchor.rows - anchor.lines.size).filter { start ->
                anchor.lines.indices.all { offset -> lines[start + offset] == anchor.lines[offset] }
            }
            // 不能把原坐标留给新内容，也不能在重复行中猜测选区位置。
            val start = matches.singleOrNull() ?: run {
                clearProgramSelection()
                return
            }
            selectionStartRowField.setInt(controller, start)
            selectionEndRowField.setInt(controller, start + anchor.lines.lastIndex)
            selectionStartColField.setInt(controller, anchor.startColumn)
            selectionEndColField.setInt(controller, anchor.endColumn)
            renderSelection.invoke(controller)
        }
    }

    private fun freezeProgramSelection() {
        val anchor = programSelection ?: return
        synchronized(anchor.emulator) {
            updateProgramSelection()
            if (programSelection != null && isSelectingText()) setInputPaused.invoke(anchor.emulator, true)
            stopProgramTracking()
        }
    }

    private fun clearProgramSelection() {
        stopProgramTracking()
        selectionStartTimeField.setLong(controller, 0L)
        terminalView.stopTextSelectionMode()
    }

    private fun stopProgramTracking() {
        programTree?.takeIf { it.isAlive }?.removeOnPreDrawListener(programDrawListener)
        programTree = null
        programSelection = null
    }

    private fun refreshSelection() {
        if (observedTree == null) return
        // 在库处理完手柄移动、重绘选区之后再更新镜面。
        terminalView.invalidate()
    }

    private fun observeSelection() {
        val tree = terminalView.viewTreeObserver
        tree.addOnPreDrawListener(drawListener)
        observedTree = tree
    }

    private fun startSingleCharacterSelection(event: MotionEvent) {
        if (isScaling.invoke(recognizer) as Boolean || isSelectingText()) return
        // 尽力确保终端持有焦点；某些宿主未声明 focusable 时仍应允许选择文本。
        terminalView.requestFocus()
        val emulator = getEmulator.invoke(terminalView) ?: return

        endGesture()
        pressX = event.x
        pressY = event.y
        try {
            synchronized(emulator) {
                // 沿用库的冻结、保护时间和选择生命周期，唯独不做整词扩展。
                setInputPaused.invoke(emulator, true)
                if (!selectPressedCharacter()) {
                    setInputPaused.invoke(emulator, false)
                    return
                }
                selectionStartTimeField.setLong(controller, System.currentTimeMillis())
                selectionActiveField.setBoolean(controller, true)
            }
            terminalView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            renderSelection.invoke(controller)
            setSelectionActionMode.invoke(controller)
            observeSelection()
            libraryScroller.abortAnimation()
            longPressPendingScroll = true
            longPressScrolling = false
            longPressScrollY = event.y
            selectionScrollRemainder = 0f
            terminalView.parent?.requestDisallowInterceptTouchEvent(true)
            terminalView.invalidate()
        } catch (e: Exception) {
            // 不回退到默认整词选择，也不把终端留在冻结状态。
            selectionStartTimeField.setLong(controller, 0L)
            terminalView.stopTextSelectionMode()
            setInputPaused.invoke(emulator, false)
            endGesture()
            Log.w(TAG, "初始化单字符选区失败", e)
        }
    }

    private fun terminalRowTop(row: Int, baselineOffset: Int): Int =
        (getPointY.invoke(terminalView, row) as Int) + baselineOffset

    /**
     * 在任何手柄或工具栏显示之前建立按下的单个字符选区。
     * 中文等宽字符占两格，起点向字符起始吸附，终点向字符之后吸附。
     */
    private fun selectPressedCharacter(): Boolean {
        val emulator = getEmulator.invoke(terminalView) ?: return false
        val screen = getScreen.invoke(emulator) ?: return false
        val columns = emulatorColumnsField.getInt(emulator)
        if (columns <= 0) return false

        val packed = bufferCellAt.invoke(terminalView, pressX, pressY) as Long
        val column = (packed ushr 32).toInt().coerceIn(0, columns - 1)
        val row = packed.toInt()
        val start = snapToColumn.invoke(screen, row, column, snapStart) as Int
        val endExclusive = if (column + 1 >= columns) {
            columns
        } else {
            snapToColumn.invoke(screen, row, column + 1, snapEnd) as Int
        }
        val end = (endExclusive - 1).coerceIn(start, columns - 1)

        selectionStartRowField.setInt(controller, row)
        selectionEndRowField.setInt(controller, row)
        selectionStartColField.setInt(controller, start)
        selectionEndColField.setInt(controller, end)
        return true
    }

    private fun showSelectionRow() {
        val renderer = rendererField.get(terminalView)
        val lineHeight = lineSpacingField.getInt(renderer)
        val baselineOffset = baselineOffsetField.getInt(renderer)
        val fontWidth = fontWidthField.getFloat(renderer)
        if (lineHeight <= 0 || fontWidth <= 0f) {
            hideMagnifier()
            return
        }
        getSelectors.invoke(controller, selection)

        val endpoint = draggedEndpoint
        val framedRow: Int
        val centerColumn: Float
        val rowTop: Int
        if (endpoint == null) {
            // 长按取景对准按下的那一行；选区之后跨行也仍以按下行为准。
            val packed = bufferCellAt.invoke(terminalView, pressX, pressY) as Long
            val pressedColumn = (packed ushr 32).toInt()
            val pressedRow = packed.toInt()
            framedRow = pressedRow.coerceIn(selection[0], selection[1])
            rowTop = terminalRowTop(framedRow, baselineOffset)
            centerColumn = pressedColumn + 0.5f
        } else {
            framedRow = selection[endpoint]
            rowTop = terminalRowTop(framedRow, baselineOffset)
            centerColumn = (if (endpoint == 0) selection[2] else selection[3]) + 0.5f
        }

        terminalView.getWindowVisibleDisplayFrame(windowFrame)
        terminalView.getLocationOnScreen(screenLocation)
        if (!terminalView.getLocalVisibleRect(visibleRect) ||
            rowTop < visibleRect.top || rowTop + lineHeight > visibleRect.bottom
        ) {
            hideMagnifier()
            return
        }

        // 留白是镜面内的背景，不能把相邻行也当成可见取景内容。
        val sourcePadding = (CONTENT_PADDING_DP * density / ZOOM).roundToInt().coerceAtLeast(1)
        val height = ((lineHeight + sourcePadding * 2) * ZOOM).roundToInt()
        // 文字可进入半圆端头的中部；按文字区上下角计算最小安全边距，
        // 不再留出整个半径的空白。额外预留 2px，覆盖采样中心和缩放取整。
        val radius = height / 2f
        val halfContentHeight = lineHeight * ZOOM / 2f + 1f
        val sidePadding = ceil(
            radius - sqrt((radius * radius - halfContentHeight * halfContentHeight).coerceAtLeast(0f)) +
                SIDE_PADDING_DP * density + 2f
        ).toInt().coerceAtMost(ceil(radius).toInt())
        val horizontalPadding = sidePadding * 2
        val maxContentWidth = (visibleRect.width() - horizontalPadding) / ZOOM
        if (maxContentWidth <= fontWidth) {
            hideMagnifier()
            return
        }
        val maxColumns = floor(maxContentWidth / fontWidth).toInt().coerceAtLeast(1)
        val preferredColumns = minOf(CONTENT_COLUMNS, maxColumns)

        val emulator = getEmulator.invoke(terminalView) ?: run {
            hideMagnifier()
            return
        }
        val screen = getScreen.invoke(emulator) ?: run {
            hideMagnifier()
            return
        }
        val columns = emulatorColumnsField.getInt(emulator)
        if (columns <= 0) {
            hideMagnifier()
            return
        }
        val targetColumn = centerColumn.coerceIn(0.5f, columns - 0.5f)
        val targetStartCol =
            snapToColumn.invoke(screen, framedRow, targetColumn.toInt(), snapStart) as Int
        // 句中空格可展示两侧文字；句首、句末和整行空白不能仅靠单侧文字显示。
        if (!hasMagnifierContent(screen, framedRow, targetStartCol, 0, columns)) {
            hideMagnifier()
            return
        }
        val targetEndCol = if (targetStartCol + 1 >= columns) columns else {
            snapToColumn.invoke(screen, framedRow, targetStartCol + 1, snapEnd) as Int
        }
        val mirrorFraming = endpoint == 0

        // 取景从字符边界开始和结束，避免左右两端出现半个汉字。
        var contentStartCol = 0
        var contentEndCol = 0
        var contentFits = false
        for (span in preferredColumns downTo 1) {
            // 右手柄/长按：目标前留一个汉字，位于第 2 位；左手柄镜像到第 3 位。
            // 按完整字符边界计算，触及同一宽字符的两半格不会改变取景。
            val preferredStart = (if (mirrorFraming) {
                targetEndCol - span + span / 4
            } else {
                targetStartCol - span / 4
            })
                .coerceIn(0, (columns - span).coerceAtLeast(0))
            // 宽字符吸附边界时会改变窗口的一格；尝试附近起点，避免目标字被排除，
            // 同时保持字符边界且优先采用最接近目标位置的窗口。
            for (shift in 0..MAX_ALIGNMENT_SHIFT * 2) {
                val offset = if (shift == 0) 0
                else if (shift % 2 == 1) -(shift + 1) / 2
                else shift / 2
                val candidateStart = preferredStart + if (mirrorFraming) -offset else offset
                if (candidateStart !in 0..(columns - span).coerceAtLeast(0)) continue

                val startCol: Int
                val endCol: Int
                if (mirrorFraming) {
                    val candidateEnd = candidateStart + span
                    endCol = if (candidateEnd >= columns) columns else {
                        snapToColumn.invoke(screen, framedRow, candidateEnd, snapEnd) as Int
                    }
                    startCol = snapToColumn.invoke(
                        screen, framedRow, (endCol - span).coerceAtLeast(0), snapEnd
                    ) as Int
                } else {
                    startCol = snapToColumn.invoke(screen, framedRow, candidateStart, snapStart) as Int
                    val desiredEnd = (startCol + span).coerceAtMost(columns)
                    // 终点向内对齐，避免 8 格取景向两侧扩展后又显示成 5 个汉字。
                    endCol = if (desiredEnd >= columns) columns else {
                        snapToColumn.invoke(screen, framedRow, desiredEnd, snapStart) as Int
                    }
                }
                if (endCol <= startCol || targetColumn < startCol || targetColumn >= endCol) continue
                if (!hasMagnifierContent(screen, framedRow, targetStartCol, startCol, endCol)) continue
                val candidateWidth =
                    ((endCol - startCol) * fontWidth * ZOOM).roundToInt() + horizontalPadding
                if (candidateWidth <= visibleRect.width()) {
                    contentStartCol = startCol
                    contentEndCol = endCol
                    contentFits = true
                    break
                }
            }
            if (contentFits) break
        }
        if (!contentFits) {
            hideMagnifier()
            return
        }

        val contentStartX = contentStartCol * fontWidth
        val contentEndX = contentEndCol * fontWidth
        val contentCenterX = (contentStartX + contentEndX) / 2f
        val contentWidth = (contentEndX - contentStartX).coerceAtLeast(fontWidth)
        val width = minOf((contentWidth * ZOOM).roundToInt() + horizontalPadding, visibleRect.width())
        if (width <= height) {
            hideMagnifier()
            return
        }

        // 镜面随当前端点所在行移动，底边与选中行顶部始终隔一行高度。
        // 顶部空间不足时隐藏，不改间距或挤到选中文字上。
        val windowTop = rowTop - lineHeight - height
        if (windowTop + screenLocation[1] < windowFrame.top) {
            hideMagnifier()
            return
        }

        val lens = magnifier ?: TerminalSelectionLens(terminalView, ELEVATION_DP * density)
            .also { magnifier = it }

        fun clampCenter(x: Float, size: Int): Float =
            x.coerceIn(
                (visibleRect.left + size / 2).toFloat(),
                (visibleRect.right - (size - size / 2)).toFloat()
            )

        lens.show(
            width, height, contentStartX, contentEndX, rowTop, lineHeight, ZOOM,
            clampCenter(contentCenterX, width), windowTop, terminalView.colorScheme.background
        )
    }

    private fun hasMagnifierContent(screen: Any, row: Int, target: Int, start: Int, end: Int): Boolean {
        fun hasText(column: Int) = !(isCellBlank.invoke(screen, column, row) as Boolean)
        return hasText(target) ||
            ((start until target).any(::hasText) && (target + 1 until end).any(::hasText))
    }

    private fun hideMagnifier() {
        magnifier?.dismiss()
    }

    private fun endGesture() {
        observedTree?.takeIf { it.isAlive }?.let { tree ->
            tree.removeOnPreDrawListener(drawListener)
            tree.unregisterFrameCommitCallback(refreshMagnifier)
        }
        observedTree = null
        draggedEndpoint = null
        hideMagnifier()
    }

    fun dispose() {
        stopSelectionFling()
        stopProgramTracking()
        terminalView.parent?.requestDisallowInterceptTouchEvent(false)
        endGesture()
        if (gestureListenerField.get(recognizer) === gestureListener) {
            gestureListenerField.set(recognizer, originalGestureListener)
        }
        terminalView.setOnTouchListener(null)
        terminalView.removeOnAttachStateChangeListener(detachListener)
        handles.forEach { handle ->
            handle.setOnTouchListener(null)
            handle.removeOnAttachStateChangeListener(detachListener)
        }
        magnifier = null
    }

    companion object {
        private const val TAG = "TerminalSelectionMagnifier"
        // 最多 4 个全角汉字（每字占两格），中英文混排时也不截断字符。
        private const val CONTENT_COLUMNS = 8
        private const val MAX_ALIGNMENT_SHIFT = 2
        private const val CONTENT_PADDING_DP = 4
        private const val SIDE_PADDING_DP = 1
        private const val ELEVATION_DP = 8f
        private const val ZOOM = 1.15f

        private fun Class<*>.field(name: String) = getDeclaredField(name).apply {
            isAccessible = true
        }

        fun attach(terminalView: TerminalView): TerminalSelectionMagnifier? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
            return runCatching { TerminalSelectionMagnifier(terminalView) }
                .onFailure { Log.w(TAG, "初始化终端放大镜失败", it) }
                .getOrNull()
        }
    }
}
