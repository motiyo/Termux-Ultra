package com.termux.app.terminal.shell

import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.Magnifier
import com.awkoo.libterminal.view.TerminalView
import kotlin.math.abs

/**
 * 终端文字选择放大镜。
 *
 * libterminal 的选择手柄是内部类，App 侧没有公开引用。这里通过反射取出
 * TextSelectionCursorController 的 startHandle / endHandle，给它们挂一个
 * 只观察、不消费的 OnTouchListener，再用系统 [Magnifier] 显示放大镜：
 * 拖动左右手柄时跟随手指，长按选词时也会在系统长按超时后出现。
 *
 * 反射失败只降级为「没有放大镜」，终端本身的触摸/选择逻辑完全不受影响。
 * 当前 proguard 规则整体 keep 了 com.awkoo.libterminal.**，字段不会被重命名。
 */
internal class TerminalSelectionMagnifier private constructor(
    private val terminalView: TerminalView,
    private val handles: List<View>
) {
    private val density = terminalView.resources.displayMetrics.density
    private val screenLocation = IntArray(2)
    private val touchSlop = ViewConfiguration.get(terminalView.context).scaledTouchSlop
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()

    private val handleTouchListeners = mutableListOf<Pair<View, View.OnTouchListener>>()
    private val handleAttachListeners = mutableListOf<Pair<View, View.OnAttachStateChangeListener>>()

    private var magnifier: Magnifier? = null

    private var longPressRunnable: Runnable? = null
    private var longPressMagnifierActive = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f

    private val terminalTouchListener = View.OnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    lastRawX = downRawX
                    lastRawY = downRawY
                    longPressMagnifierActive = false
                    scheduleLongPressMagnifier()
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) {
                    return@OnTouchListener false
                }
                lastRawX = event.rawX
                lastRawY = event.rawY
                if (longPressRunnable != null) {
                    // 移动超过 touch slop 说明是滚动而不是长按，取消放大镜。
                    if (abs(lastRawX - downRawX) > touchSlop ||
                        abs(lastRawY - downRawY) > touchSlop
                    ) {
                        cancelLongPressMagnifier()
                    }
                } else if (longPressMagnifierActive) {
                    showAtRaw(lastRawX, lastRawY)
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelLongPressMagnifier()
                longPressMagnifierActive = false
                dismiss()
            }
        }
        false
    }

    init {
        handles.forEach { handle ->
            val touch = View.OnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                        showAtRaw(event.rawX, event.rawY)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dismiss()
                }
                false
            }
            handle.setOnTouchListener(touch)
            handleTouchListeners += handle to touch

            val attach = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) = dismiss()
            }
            handle.addOnAttachStateChangeListener(attach)
            handleAttachListeners += handle to attach
        }
        terminalView.setOnTouchListener(terminalTouchListener)
    }

    private fun scheduleLongPressMagnifier() {
        cancelLongPressMagnifier()
        val runnable = Runnable {
            longPressRunnable = null
            longPressMagnifierActive = true
            showAtRaw(lastRawX, lastRawY)
        }
        longPressRunnable = runnable
        terminalView.postDelayed(runnable, longPressTimeout)
    }

    private fun cancelLongPressMagnifier() {
        longPressRunnable?.let { terminalView.removeCallbacks(it) }
        longPressRunnable = null
    }

    private fun showAtRaw(rawX: Float, rawY: Float) {
        val magnifier = ensureMagnifier() ?: return
        terminalView.getLocationOnScreen(screenLocation)
        val x = (rawX - screenLocation[0]).coerceIn(0f, terminalView.width.toFloat())
        val y = (rawY - screenLocation[1]).coerceIn(0f, terminalView.height.toFloat())
        runCatching { magnifier.show(x, y) }
    }

    private fun ensureMagnifier(): Magnifier? {
        magnifier?.let { return it }
        return runCatching {
            Magnifier.Builder(terminalView)
                .setSize(
                    (MAGNIFIER_WIDTH_DP * density).toInt(),
                    (MAGNIFIER_HEIGHT_DP * density).toInt()
                )
                .setCornerRadius(MAGNIFIER_CORNER_RADIUS_DP * density)
                .setElevation(MAGNIFIER_ELEVATION_DP * density)
                .setInitialZoom(MAGNIFIER_ZOOM)
                .build()
        }.onFailure {
            Log.w(TAG, "创建放大镜失败", it)
        }.getOrNull()?.also { magnifier = it }
    }

    private fun dismiss() {
        runCatching { magnifier?.dismiss() }
    }

    fun dispose() {
        cancelLongPressMagnifier()
        longPressMagnifierActive = false
        terminalView.setOnTouchListener(null)
        handleTouchListeners.forEach { (view, listener) -> view.setOnTouchListener(null) }
        handleAttachListeners.forEach { (view, listener) ->
            view.removeOnAttachStateChangeListener(listener)
        }
        handleTouchListeners.clear()
        handleAttachListeners.clear()
        dismiss()
        magnifier = null
    }

    companion object {
        private const val TAG = "TerminalSelectionMagnifier"

        // 与系统文本放大镜保持一致的尺寸/圆角/放大倍率。
        private const val MAGNIFIER_WIDTH_DP = 88
        private const val MAGNIFIER_HEIGHT_DP = 48
        private const val MAGNIFIER_CORNER_RADIUS_DP = 8f
        private const val MAGNIFIER_ELEVATION_DP = 8f
        private const val MAGNIFIER_ZOOM = 1.5f

        fun attach(terminalView: TerminalView): TerminalSelectionMagnifier? {
            return try {
                val controllerField = terminalView.javaClass
                    .getDeclaredField("textSelectionCursorController")
                controllerField.isAccessible = true
                val controller = controllerField.get(terminalView)

                val handles = listOf("startHandle", "endHandle").mapNotNull { name ->
                    runCatching {
                        val field = controller.javaClass.getDeclaredField(name)
                        field.isAccessible = true
                        field.get(controller) as? View
                    }.getOrNull()
                }

                if (handles.isEmpty()) {
                    Log.w(TAG, "未找到 libterminal 选择手柄，放大镜关闭")
                    null
                } else {
                    TerminalSelectionMagnifier(terminalView, handles)
                }
            } catch (e: Exception) {
                Log.w(TAG, "读取 libterminal 选择手柄失败，放大镜关闭", e)
                null
            }
        }
    }
}
