package com.termux.app.terminal.shell

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import com.awkoo.libterminal.engine.TerminalSession
import com.awkoo.libterminal.view.TerminalView
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@ConscryptMode(ConscryptMode.Mode.OFF)
@LooperMode(LooperMode.Mode.PAUSED)
class TerminalSelectionMagnifierTest {
    private lateinit var activity: ActivityController<Activity>
    private lateinit var terminal: TerminalView
    private lateinit var session: TerminalSession
    private lateinit var emulator: Any
    private lateinit var controller: Any
    private lateinit var recognizer: Any
    private lateinit var originalListener: Any
    private var magnifier: TerminalSelectionMagnifier? = null

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(Activity::class.java).setup()
        activity.get().setTheme(android.R.style.Theme_Material_Light_NoActionBar)
        terminal = TerminalView(activity.get()).apply {
            // Compose 包装层会设置这两项；直接构造时需要同样的焦点行为。
            isFocusable = true
            isFocusableInTouchMode = true
        }
        activity.get().setContentView(terminal)
        terminal.layout(0, 0, 800, 800)
        // Robolectric 的 LEGACY 图形模式不计算字体度量；固定度量让列/行换算可预测。
        val renderer = TerminalView::class.java.field("renderer").get(terminal)!!
        renderer.javaClass.field("fontWidth").setFloat(renderer, 10f)
        renderer.javaClass.field("fontLineSpacing").setInt(renderer, 20)
        renderer.javaClass.field("baselineOffset").setInt(renderer, 5)
        session = TerminalSession(1, MutableStateFlow("selection-test")) { _, _, _, _ ->
            error("The selection test must not launch a process")
        }
        terminal.currentSession = session
        val viewClass = TerminalView::class.java
        emulator = viewClass.methods.single { it.name.startsWith("getEmulator") }.invoke(terminal)!!
        controller = viewClass.field("textSelectionCursorController").get(terminal)!!
        val handler = viewClass.field("touchHandler").get(terminal)!!
        recognizer = handler.javaClass.getMethod("getGestureRecognizer").invoke(handler)!!
        originalListener = recognizer.javaClass.field("listener").get(recognizer)!!
        append("甲乙丙丁戊己庚辛壬癸")
        magnifier = TerminalSelectionMagnifier.attach(terminal)
        assertNotNull(magnifier)
    }

    @After
    fun tearDown() {
        stopSelection()
        magnifier?.dispose()
        terminal.dispose()
        session.finishIfRunning()
        activity.pause().stop().destroy()
    }

    @Test
    fun repeatedLongPressesSelectOneWholeCharacterBeforeAnyDrawEvenAfterCancel() {
        val renderer = TerminalView::class.java.field("renderer").get(terminal)!!
        val fontWidth = renderer.javaClass.getField("fontWidth").getFloat(renderer)
        val rowHeight = renderer.javaClass.getField("fontLineSpacing").getInt(renderer)
        val baseline = renderer.javaClass.getField("baselineOffset").getInt(renderer)
        val listenerType = recognizer.javaClass.field("listener").type
        val onLongPress = listenerType.getMethod("onLongPress", MotionEvent::class.java)

        repeat(40) { attempt ->
            val character = attempt % 10
            val half = attempt % 2
            val x = (character * 2 + half + 0.5f) * fontWidth
            val y = baseline + rowHeight / 2f
            // Reproduce a lost pre-draw observer: the callback must still initialize
            // the correct selection synchronously, without a later frame to fix it.
            motion(MotionEvent.ACTION_DOWN, x, y).useEvent { terminal.dispatchTouchEvent(it) }
            if (attempt % 2 == 0) {
                motion(MotionEvent.ACTION_CANCEL, x, y).useEvent { terminal.dispatchTouchEvent(it) }
            }
            motion(MotionEvent.ACTION_DOWN, x, y).useEvent { event ->
                val listener = recognizer.javaClass.field("listener").get(recognizer)
                onLongPress.invoke(listener, event)
            }

            val selectors = IntArray(4)
            controller.javaClass.getMethod("getSelectors", IntArray::class.java).invoke(controller, selectors)
            assertArrayEquals(
                "Single character must already be installed before drawing, attempt $attempt",
                intArrayOf(0, 0, character * 2, character * 2 + 1), selectors
            )
            assertTrue(controller.javaClass.getMethod("isActive").invoke(controller) as Boolean)
            assertTrue(emulator.javaClass.field("isPaused").getBoolean(emulator))
            motion(MotionEvent.ACTION_UP, x, y).useEvent { terminal.dispatchTouchEvent(it) }
            stopSelection()
        }
    }

    @Test
    fun otherGesturesStillDelegateAndDisposalRestoresTheOriginalListener() {
        val listenerField = recognizer.javaClass.field("listener")
        val listener = listenerField.get(recognizer)
        val onDown = listenerField.type.getMethod(
            "onDown", Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
        )
        assertEquals(onDown.invoke(originalListener, 1f, 1f), onDown.invoke(listener, 1f, 1f))
        magnifier!!.dispose()
        magnifier = null
        assertSame(originalListener, listenerField.get(recognizer))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun rowFrameHasOpaqueBackgroundAtEveryEdgeAndNeverIncludesAdjacentWhiteRows() {
        val paint = Paint()
        val source = object : View(activity.get()) {
            override fun onDraw(canvas: Canvas) {
                canvas.drawColor(Color.WHITE)
                paint.color = Color.BLACK
                canvas.drawRect(0f, 30f, 120f, 50f, paint)
                paint.color = Color.RED
                canvas.drawRect(40f, 30f, 48f, 50f, paint)
            }
        }
        source.layout(0, 0, 120, 120)
        val sourceRow = Bitmap.createBitmap(48, 20, Bitmap.Config.ARGB_8888)
        for (width in listOf(97, 98)) {
            for (height in listOf(39, 40)) {
                val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                drawTerminalSelectionFrame(source, frame, 24f, 72f, 30, 20, 1.35f, Color.BLACK, sourceRow)
                for (x in 0 until width) {
                    assertEquals(Color.BLACK, frame.getPixel(x, 0))
                    assertEquals(Color.BLACK, frame.getPixel(x, height - 1))
                }
                for (y in 0 until height) {
                    assertEquals(Color.BLACK, frame.getPixel(0, y))
                    assertEquals(Color.BLACK, frame.getPixel(width - 1, y))
                }
                assertEquals(Color.RED, frame.getPixel(width / 2 - 5, height / 2))
                for (x in 0 until width) {
                    for (y in 0 until height) {
                        assertTrue("Adjacent row leaked at $x,$y", frame.getPixel(x, y) != Color.WHITE)
                    }
                }
                frame.recycle()
            }
        }
        sourceRow.recycle()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun rowIsDrawnAtOriginalScaleAndReusedBitmapDoesNotKeepOldContent() {
        var color = Color.RED
        val transform = FloatArray(9)
        val source = object : View(activity.get()) {
            @Suppress("DEPRECATION")
            override fun onDraw(canvas: Canvas) {
                canvas.getMatrix().getValues(transform)
                canvas.drawColor(color)
            }
        }
        source.layout(0, 0, 120, 120)
        val frame = Bitmap.createBitmap(98, 40, Bitmap.Config.ARGB_8888)
        val sourceRow = Bitmap.createBitmap(48, 20, Bitmap.Config.ARGB_8888)
        for (newColor in listOf(Color.RED, Color.GREEN)) {
            color = newColor
            drawTerminalSelectionFrame(source, frame, 24f, 72f, 30, 20, 1.35f, Color.BLACK, sourceRow)
            assertEquals(1f, transform[Matrix.MSCALE_X], 0f)
            assertEquals(1f, transform[Matrix.MSCALE_Y], 0f)
            assertEquals(newColor, frame.getPixel(frame.width / 2, frame.height / 2))
            assertEquals(Color.BLACK, frame.getPixel(0, 0))
        }
        sourceRow.recycle()
        frame.recycle()
    }

    private fun stopSelection() {
        controller.javaClass.field("showStartTime").setLong(controller, 0L)
        terminal.stopTextSelectionMode()
    }

    private fun append(text: String) {
        val bytes = text.toByteArray()
        emulator.javaClass.getMethod("append", ByteArray::class.java, Int::class.javaPrimitiveType!!)
            .invoke(emulator, bytes, bytes.size)
    }

    private fun motion(action: Int, x: Float, y: Float) =
        MotionEvent.obtain(0L, 0L, action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }

    private inline fun MotionEvent.useEvent(block: (MotionEvent) -> Unit) {
        try {
            block(this)
        } finally {
            recycle()
        }
    }

    private fun Class<*>.field(name: String) = getDeclaredField(name).apply { isAccessible = true }
}
