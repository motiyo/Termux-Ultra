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
    // getPointY 是 Kotlin internal 方法，JVM 方法名带有模块名后缀。
    private val getPointY = viewClass.methods.single { it.name.substringBefore('$') == "getPointY" }
    private val rendererField = viewClass.field("renderer")
    private val lineSpacingField = rendererField.type.getField("fontLineSpacing")
    private val baselineOffsetField = rendererField.type.getField("baselineOffset")
    private val fontWidthField = rendererField.type.getField("fontWidth")
    private val handles = listOf("startHandle", "endHandle").map {
        controllerClass.field(it).get(controller) as View
    }

    private val density = terminalView.resources.displayMetrics.density
    private val selection = IntArray(4)
    private val visibleRect = Rect()
    private val windowFrame = Rect()
    private val screenLocation = IntArray(2)
    private val windowLocation = IntArray(2)
    private val paddingOverlay = RowPaddingOverlay()

    private var magnifier: Magnifier? = null
    private var lastPlacement: LensPlacement? = null
    private var observedTree: ViewTreeObserver? = null
    private var draggedEndpoint: Int? = null
    private var pressX = 0f
    private var pressY = 0f
    private var touchRawY = 0f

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
        // 等选区这帧提交后再取像素，避免拖动时采到上一帧的终端画面。
        observedTree?.let { tree ->
            tree.unregisterFrameCommitCallback(refreshMagnifier)
            tree.registerFrameCommitCallback(refreshMagnifier)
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
                        pressX = event.x
                        pressY = event.y
                        touchRawY = event.rawY
                        observeSelection()
                    }
                }
                MotionEvent.ACTION_MOVE -> updateTouchPosition(event)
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
                        touchRawY = event.rawY
                        observeSelection()
                        terminalView.invalidate()
                    }
                    MotionEvent.ACTION_MOVE -> updateTouchPosition(event)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> endGesture()
                }
                false
            }
        }
    }

    private fun isSelectingText() = isSelectionActive.invoke(controller) as Boolean

    private fun updateTouchPosition(event: MotionEvent) {
        if (observedTree == null) return
        touchRawY = event.rawY
        // 即使手柄仍停在同一格，也要随手指更新镜面位置。
        terminalView.invalidate()
    }

    private fun observeSelection() {
        val tree = terminalView.viewTreeObserver
        tree.addOnPreDrawListener(drawListener)
        observedTree = tree
    }

    private fun terminalRowTop(row: Int, baselineOffset: Int): Int =
        (getPointY.invoke(terminalView, row) as Int) + baselineOffset

    private fun showSelectionRow() {
        val renderer = rendererField.get(terminalView)
        val lineHeight = lineSpacingField.getInt(renderer)
        val baselineOffset = baselineOffsetField.getInt(renderer)
        getSelectors.invoke(controller, selection)

        val endpoint = draggedEndpoint
        val rowTop: Int
        val sourceX: Float
        if (endpoint == null) {
            // 单词跨软折行时，长按取景仍对准最初触到的那一行。
            val touchedRow = ((pressY - baselineOffset) / lineHeight).toInt()
            rowTop = (baselineOffset + touchedRow * lineHeight)
                .coerceIn(
                    terminalRowTop(selection[0], baselineOffset),
                    terminalRowTop(selection[1], baselineOffset)
                )
            sourceX = pressX
        } else {
            rowTop = terminalRowTop(selection[endpoint], baselineOffset)
            // 结束手柄在最后一个选中字符的右边界。
            val column = if (endpoint == 0) selection[2] else selection[3] + 1
            sourceX = column * fontWidthField.getFloat(renderer)
        }

        // 留白是镜面内的背景，不能把相邻行也当成可见取景内容。
        val sourcePadding = (CONTENT_PADDING_DP * density / ZOOM).roundToInt().coerceAtLeast(1)
        val height = ((lineHeight + sourcePadding * 2) * ZOOM).roundToInt()
        terminalView.getWindowVisibleDisplayFrame(windowFrame)
        terminalView.getLocationOnScreen(screenLocation)
        // 手柄在文字下方，触点还会偏离手柄尖端；只留行间距不足以避开手指。
        // 取景仍对准选中行，镜面底边同时避开选中行和当前触点。
        val windowBottom = minOf(
            rowTop - (ROW_GAP_DP * density).roundToInt(),
            (touchRawY - screenLocation[1] - FINGER_CLEARANCE_DP * density).roundToInt()
        )
        val windowTop = windowBottom - height
        if (!terminalView.getLocalVisibleRect(visibleRect) ||
            rowTop < visibleRect.top || rowTop + lineHeight > visibleRect.bottom ||
            windowTop + screenLocation[1] < windowFrame.top
        ) {
            hideMagnifier()
            return
        }

        val width = maxOf((WIDTH_DP * density).roundToInt(), height + 1)
            .coerceAtMost(visibleRect.width())
        if (width <= height) {
            hideMagnifier()
            return
        }

        val lens = magnifier?.takeIf { it.width == width && it.height == height }
            ?: Magnifier.Builder(terminalView)
                .setSize(width, height)
                .setInitialZoom(ZOOM)
                .setCornerRadius(height / 2f)
                .setElevation(ELEVATION_DP * density)
                .setOverlay(paddingOverlay)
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

        fun clampCenter(x: Float, width: Int): Float =
            x.coerceIn(
                (visibleRect.left + width / 2).toFloat(),
                (visibleRect.right - (width - width / 2)).toFloat()
            )

        // 额外采样区域由不透明背景遮住，只让选中行穿过中央的透明区域。
        val placement = LensPlacement(
            clampCenter(sourceX, lens.sourceWidth),
            (rowTop - sourcePadding + lens.sourceHeight / 2).toFloat(),
            clampCenter(sourceX, width),
            (windowTop + height / 2).toFloat()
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
            // 使用系统实际采样位置，边缘发生夹取时也不露出上下相邻行。
            val rowOffset = rowTop + windowLocation[1] - sourcePosition.y
            val scale = height.toFloat() / lens.sourceHeight
            paddingOverlay.setRow(
                ceil(rowOffset * scale),
                floor((rowOffset + lineHeight) * scale),
                terminalView.colorScheme.background
            )
        }
    }

    /** 中央透明以显示放大的终端行，上下绘制终端背景作为留白。 */
    private class RowPaddingOverlay : Drawable() {
        private val paint = Paint()
        private var rowTop = 0f
        private var rowBottom = 0f

        fun setRow(top: Float, bottom: Float, background: Int) {
            if (rowTop == top && rowBottom == bottom && paint.color == background) return
            rowTop = top
            rowBottom = bottom
            paint.color = background
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            val top = rowTop.coerceIn(0f, bounds.height().toFloat()) + bounds.top
            val bottom = rowBottom.coerceIn(0f, bounds.height().toFloat()) + bounds.top
            canvas.drawRect(
                bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), top, paint
            )
            canvas.drawRect(
                bounds.left.toFloat(), bottom, bounds.right.toFloat(), bounds.bottom.toFloat(), paint
            )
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
        hideMagnifier()
    }

    fun dispose() {
        endGesture()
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
        private const val WIDTH_DP = 88
        private const val ROW_GAP_DP = 4
        private const val CONTENT_PADDING_DP = 4
        private const val FINGER_CLEARANCE_DP = 48
        private const val ELEVATION_DP = 8f
        private const val ZOOM = 1.5f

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
