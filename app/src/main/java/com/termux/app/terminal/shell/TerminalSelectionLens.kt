package com.termux.app.terminal.shell

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.PopupWindow
import kotlin.math.ceil
import kotlin.math.roundToInt

/** 保留单行自绘，以系统放大镜的胶囊轮廓、阴影与位图缩放方式显示。 */
internal class TerminalSelectionLens(private val source: View, lensElevation: Float) {
    private var frame: Bitmap? = null
    private var sourceRow: Bitmap? = null
    private val location = IntArray(2)
    private val background = GradientDrawable()
    // 阴影在透明窗口内部绘制，避免贴着镜面边缘被弹窗裁掉。
    private val shadowPadding = ceil(lensElevation * 2f).toInt()
    private val content = object : View(source.context) {
        init {
            this.background = this@TerminalSelectionLens.background
            elevation = lensElevation
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, view.height / 2f)
                }
            }
            clipToOutline = true
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onDraw(canvas: Canvas) {
            frame?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        }
    }
    private val container = FrameLayout(source.context).apply {
        setPadding(shadowPadding, shadowPadding, shadowPadding, shadowPadding)
        clipChildren = false
        clipToPadding = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(content)
    }
    private val popup = PopupWindow(source.context).apply {
        contentView = container
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        // 阴影来自镜面自身的圆角轮廓，不使用普通弹窗背景的阴影。
        this.elevation = 0f
        isFocusable = false
        isTouchable = false
        isOutsideTouchable = false
        isClippingEnabled = false
        inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        animationStyle = 0
        enterTransition = null
        exitTransition = null
    }

    fun show(
        width: Int, height: Int, contentStartX: Float, contentEndX: Float,
        rowTop: Int, lineHeight: Int, zoom: Float,
        centerX: Float, windowTop: Int, backgroundColor: Int
    ) {
        val bitmap = frame?.takeIf { it.width == width && it.height == height }
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { frame = it }
        val rowWidth = ceil(contentEndX - contentStartX).toInt().coerceAtLeast(1)
        val row = sourceRow?.takeIf { it.width == rowWidth && it.height == lineHeight }
            ?: Bitmap.createBitmap(rowWidth, lineHeight, Bitmap.Config.ARGB_8888).also { sourceRow = it }
        drawTerminalSelectionFrame(
            source, bitmap, contentStartX, contentEndX, rowTop, lineHeight, zoom, backgroundColor, row
        )
        background.setColor(backgroundColor)
        background.cornerRadius = height / 2f
        if (content.layoutParams.width != width || content.layoutParams.height != height) {
            content.layoutParams = FrameLayout.LayoutParams(width, height)
        }
        content.invalidateOutline()
        content.invalidate()

        // 镜面坐标不含透明阴影边距，维持原来的居中和与选中行的间距。
        source.getLocationOnScreen(location)
        val left = location[0] + (centerX - width / 2f).roundToInt() - shadowPadding
        val top = location[1] + windowTop - shadowPadding
        val popupWidth = width + shadowPadding * 2
        val popupHeight = height + shadowPadding * 2
        if (popup.isShowing) {
            popup.update(left, top, popupWidth, popupHeight)
        } else {
            popup.width = popupWidth
            popup.height = popupHeight
            popup.showAtLocation(source, Gravity.NO_GRAVITY, left, top)
        }
    }

    fun dismiss() {
        popup.dismiss()
        frame = null
        sourceRow = null
    }
}

private val selectionBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

/** 先按原始字号绘制当前行，再平滑放大位图，避免在放大画布上重新栅格化文字。 */
internal fun drawTerminalSelectionFrame(
    source: View, frame: Bitmap, contentStartX: Float, contentEndX: Float,
    rowTop: Int, lineHeight: Int, zoom: Float, background: Int, sourceRow: Bitmap
) {
    sourceRow.eraseColor(background)
    val rowCanvas = Canvas(sourceRow)
    rowCanvas.translate(-contentStartX, -rowTop.toFloat())
    rowCanvas.clipRect(contentStartX, rowTop.toFloat(), contentEndX, (rowTop + lineHeight).toFloat())
    source.draw(rowCanvas)

    // 位图只包含当前行，滤波不会把相邻行的白字带进镜面边缘。
    frame.eraseColor(background)
    val canvas = Canvas(frame)
    canvas.translate(
        frame.width / 2f - (contentEndX - contentStartX) * zoom / 2f,
        frame.height / 2f - lineHeight * zoom / 2f
    )
    canvas.scale(zoom, zoom)
    canvas.clipRect(0f, 0f, contentEndX - contentStartX, lineHeight.toFloat())
    canvas.drawBitmap(sourceRow, 0f, 0f, selectionBitmapPaint)
}
