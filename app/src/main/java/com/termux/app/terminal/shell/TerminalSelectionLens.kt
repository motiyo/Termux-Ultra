package com.termux.app.terminal.shell

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.PopupWindow
import kotlin.math.roundToInt

/** 先合成单行与背景，再统一裁剪圆角，避免系统取样层在遮罩边缘露出邻行的白字。 */
internal class TerminalSelectionLens(private val source: View, elevation: Float) {
    private var frame: Bitmap? = null
    private val location = IntArray(2)
    private val background = GradientDrawable()
    private val content = object : View(source.context) {
        init {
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
    private val popup = PopupWindow(source.context).apply {
        contentView = content
        setBackgroundDrawable(background)
        this.elevation = elevation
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
        drawTerminalSelectionFrame(
            source, bitmap, contentStartX, contentEndX, rowTop, lineHeight, zoom, backgroundColor
        )
        background.setColor(backgroundColor)
        background.cornerRadius = height / 2f
        content.invalidateOutline()
        content.invalidate()

        // PopupWindow 的 NO_GRAVITY 偏移以屏幕为基准，不能使用窗口内坐标。
        source.getLocationOnScreen(location)
        val left = location[0] + (centerX - width / 2f).roundToInt()
        val top = location[1] + windowTop
        if (popup.isShowing) {
            popup.update(left, top, width, height)
        } else {
            popup.width = width
            popup.height = height
            popup.showAtLocation(source, Gravity.NO_GRAVITY, left, top)
        }
    }

    fun dismiss() {
        popup.dismiss()
    }
}

/** 只把完整字符范围内的当前行画入镜面，其余像素预先填满终端背景。 */
internal fun drawTerminalSelectionFrame(
    source: View, frame: Bitmap, contentStartX: Float, contentEndX: Float,
    rowTop: Int, lineHeight: Int, zoom: Float, background: Int
) {
    frame.eraseColor(background)
    val canvas = Canvas(frame)
    val saved = canvas.save()
    try {
        canvas.translate(
            frame.width / 2f - (contentStartX + contentEndX) / 2f * zoom,
            frame.height / 2f - (rowTop + lineHeight / 2f) * zoom
        )
        canvas.scale(zoom, zoom)
        canvas.clipRect(contentStartX, rowTop.toFloat(), contentEndX, (rowTop + lineHeight).toFloat())
        source.draw(canvas)
    } finally {
        canvas.restoreToCount(saved)
    }
}
