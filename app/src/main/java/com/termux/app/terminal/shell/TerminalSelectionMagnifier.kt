package com.termux.app.terminal.shell

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.widget.Magnifier
import com.awkoo.libterminal.view.TerminalView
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
    private val selectionStartRowField = controllerClass.field("selectionStartRow")
    private val selectionEndRowField = controllerClass.field("selectionEndRow")
    private val selectionStartColField = controllerClass.field("selectionStartCol")
    private val selectionEndColField = controllerClass.field("selectionEndCol")
    // getPointY 是 Kotlin internal 方法，JVM 方法名带有模块名后缀。
    private val getPointY = viewClass.methods.single { it.name.substringBefore('$') == "getPointY" }
    private val getEmulator = viewClass.methods.single { it.name.startsWith("getEmulator") }
    // bufferCellAt 返回 value class，JVM 名称还带有类型签名后缀。
    private val bufferCellAt = viewClass.methods.single { it.name.startsWith("bufferCellAt") }
    private val emulatorClass = Class.forName("com.awkoo.libterminal.engine.TerminalEmulator")
    private val emulatorColumnsField = emulatorClass.getField("columns")
    private val getScreen = emulatorClass.getMethod("getScreen")
    private val screenClass = Class.forName("com.awkoo.libterminal.engine.buffer.TerminalBuffer")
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
    // 手柄弹窗在整词位置创建后，update() 只异步挪窗；先丢弃旧弹窗，
    // 让修正后的 render() 直接按最终坐标创建，避免闪一下默认位置。
    private val hideHandlePopup = handles.map { it.javaClass.getMethod("hide") }

    private val density = terminalView.resources.displayMetrics.density
    private val selection = IntArray(4)
    private val visibleRect = Rect()
    private val windowFrame = Rect()
    private val screenLocation = IntArray(2)
    private val windowLocation = IntArray(2)
    private val contentOverlay = ContentMaskOverlay()

    private var magnifier: Magnifier? = null
    private var lastPlacement: LensPlacement? = null
    private var observedTree: ViewTreeObserver? = null
    private var draggedEndpoint: Int? = null
    private var selectionAdjusted = false
    private var handlesSuppressed = false
    private var pressX = 0f
    private var pressY = 0f

    private val refreshMagnifier = Runnable {
        if (observedTree == null) return@Runnable
        try {
            if (isSelectingText()) {
                showSelectionRow()
            } else {
                hideMagnifier()
            }
        } catch (e: Exception) {
            Log.w(TAG, "读取终端选区或显示放大镜失败", e)
            endGesture()
        }
    }

    private val drawListener = ViewTreeObserver.OnPreDrawListener {
        try {
            // 库会先扩展成单词，必须在首次绘制前收窄，避免整行高亮闪一下。
            // 拖动手柄时沿用已有选区，不能再重置到最初按下的字符。
            if (draggedEndpoint == null && !selectionAdjusted && isSelectingText()) {
                discardDefaultHandlePopups()
                if (!selectPressedCharacter()) {
                    // Do not let the default word selection reach a visible frame if the
                    // emulator is still initializing. Retry on the next frame instead.
                    terminalView.postInvalidateOnAnimation()
                    return@OnPreDrawListener false
                }
                selectionAdjusted = true
                revealInitialHandles()
            }
            // 等修正后的选区提交后再取像素，避免放大镜采到上一帧。
            observedTree?.let { tree ->
                tree.unregisterFrameCommitCallback(refreshMagnifier)
                tree.registerFrameCommitCallback(refreshMagnifier)
            }
        } catch (e: Exception) {
            Log.w(TAG, "绘制前修正终端选区失败", e)
            val retryCorrection = runCatching {
                draggedEndpoint == null && !selectionAdjusted && isSelectingText()
            }.getOrDefault(false)
            if (retryCorrection) {
                terminalView.postInvalidateOnAnimation()
                return@OnPreDrawListener false
            }
            endGesture()
        }
        true
    }

    private val detachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit

        override fun onViewDetachedFromWindow(v: View) {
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
                    endGesture()
                    if (event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) && !isSelectingText()) {
                        // TextSelectionCursorController.show() synchronously lays out and shows
                        // the default (word-expanded) handles. Keep them invisible until the
                        // pre-draw correction has installed the pressed character.
                        suppressInitialHandles()
                        pressX = event.x
                        pressY = event.y
                        observeSelection()
                    }
                }
                MotionEvent.ACTION_MOVE -> refreshSelection()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN ->
                    endGesture()
            }
            false
        }

        handles.forEachIndexed { index, handle ->
            handle.addOnAttachStateChangeListener(detachListener)
            handle.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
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
    }

    private fun isSelectingText() = isSelectionActive.invoke(controller) as Boolean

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

    private fun suppressInitialHandles() {
        if (handlesSuppressed) return
        handlesSuppressed = true
        handles.forEach { it.visibility = View.INVISIBLE }
    }

    /** 在首次绘制前移除按整词位置创建的弹窗；它们此时仍是隐藏的，不会看到跳动。 */
    private fun discardDefaultHandlePopups() {
        if (!handlesSuppressed) return
        handles.forEachIndexed { index, handle ->
            runCatching { hideHandlePopup[index].invoke(handle) }
                .onFailure { Log.w(TAG, "丢弃默认选择手柄失败", it) }
        }
    }

    private fun revealInitialHandles() {
        if (!handlesSuppressed) return
        handles.forEach { it.visibility = View.VISIBLE }
        handlesSuppressed = false
    }

    private fun terminalRowTop(row: Int, baselineOffset: Int): Int =
        (getPointY.invoke(terminalView, row) as Int) + baselineOffset

    /**
     * 长按后把库扩展出来的单词选区收窄为按下的单个字符。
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
        renderSelection.invoke(controller)
        // 选区高亮由 TerminalView.onDraw 读取，需主动重绘才会收窄到单字符。
        terminalView.invalidate()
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
        // 行中有文字不代表当前指向的位置有内容。拖到空格时不显示空白镜面。
        if (isCellBlank.invoke(screen, targetStartCol, framedRow) as Boolean) {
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

        val lens = magnifier?.takeIf { it.width == width && it.height == height }
            ?: Magnifier.Builder(terminalView)
                .setSize(width, height)
                .setInitialZoom(ZOOM)
                .setCornerRadius(height / 2f)
                .setElevation(ELEVATION_DP * density)
                .setOverlay(contentOverlay)
                .setSourceBounds(
                    Magnifier.SOURCE_BOUND_MAX_VISIBLE,
                    Magnifier.SOURCE_BOUND_MAX_IN_SURFACE,
                    Magnifier.SOURCE_BOUND_MAX_VISIBLE,
                    Magnifier.SOURCE_BOUND_MAX_IN_SURFACE
                )
                // 保留指定的纵向位置，避免系统把镜面下移到选中行上。
                .setClippingEnabled(false)
                .build()
                .also {
                    hideMagnifier()
                    magnifier = it
                }

        fun clampCenter(x: Float, size: Int): Float =
            x.coerceIn(
                (visibleRect.left + size / 2).toFloat(),
                (visibleRect.right - (size - size / 2)).toFloat()
            )

        val placement = LensPlacement(
            clampCenter(contentCenterX, lens.sourceWidth),
            rowTop + lineHeight / 2f,
            clampCenter(contentCenterX, width),
            windowTop + height / 2f
        )
        if (placement == lastPlacement && lens.position != null) {
            // 滚回历史时，屏幕坐标不变也可能已换成另一行内容。
            lens.update()
        } else {
            lens.show(placement.sourceX, placement.sourceY, placement.windowX, placement.windowY)
            lastPlacement = placement
        }
        lens.sourcePosition?.let { sourcePosition ->
            terminalView.getLocationInWindow(windowLocation)
            // 使用系统实际采样位置；边缘夹取后仍只露出中央的选中行。
            val scaleX = width.toFloat() / lens.sourceWidth
            val scaleY = height.toFloat() / lens.sourceHeight
            val rowOffset = rowTop + windowLocation[1] - sourcePosition.y
            val contentLeft = contentStartX + windowLocation[0] - sourcePosition.x
            val contentRight = contentEndX + windowLocation[0] - sourcePosition.x
            contentOverlay.setContent(
                ceil(contentLeft * scaleX),
                floor(contentRight * scaleX),
                ceil(rowOffset * scaleY),
                floor((rowOffset + lineHeight) * scaleY),
                terminalView.colorScheme.background
            )
        }
    }

    /** 只露出中央的选中行，其余区域绘制终端背景作为留白和半圆端头。 */
    private class ContentMaskOverlay : Drawable() {
        private val paint = Paint()
        private var contentLeft = 0f
        private var contentRight = 0f
        private var rowTop = 0f
        private var rowBottom = 0f

        fun setContent(left: Float, right: Float, top: Float, bottom: Float, background: Int) {
            if (contentLeft == left && contentRight == right &&
                rowTop == top && rowBottom == bottom && paint.color == background
            ) return
            contentLeft = left
            contentRight = right
            rowTop = top
            rowBottom = bottom
            paint.color = background
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            val width = bounds.width().toFloat()
            val height = bounds.height().toFloat()
            val left = contentLeft.coerceIn(0f, width) + bounds.left
            val right = contentRight.coerceIn(0f, width) + bounds.left
            val top = rowTop.coerceIn(0f, height) + bounds.top
            val bottom = rowBottom.coerceIn(0f, height) + bounds.top
            canvas.drawRect(
                bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), top, paint
            )
            canvas.drawRect(
                bounds.left.toFloat(), bottom, bounds.right.toFloat(), bounds.bottom.toFloat(), paint
            )
            if (left > bounds.left) {
                canvas.drawRect(bounds.left.toFloat(), top, left, bottom, paint)
            }
            if (right < bounds.right) {
                canvas.drawRect(right, top, bounds.right.toFloat(), bottom, paint)
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private data class LensPlacement(
        val sourceX: Float,
        val sourceY: Float,
        val windowX: Float,
        val windowY: Float
    )

    private fun hideMagnifier() {
        magnifier?.dismiss()
        lastPlacement = null
    }

    private fun endGesture() {
        observedTree?.takeIf { it.isAlive }?.let { tree ->
            tree.removeOnPreDrawListener(drawListener)
            tree.unregisterFrameCommitCallback(refreshMagnifier)
        }
        observedTree = null
        draggedEndpoint = null
        selectionAdjusted = false
        if (!isSelectingText()) revealInitialHandles()
        hideMagnifier()
    }

    fun dispose() {
        endGesture()
        revealInitialHandles()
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
        private const val ZOOM = 1.35f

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
