package com.termux.app.terminal.shell

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.Scroller
import com.awkoo.libterminal.engine.TerminalSession
import com.awkoo.libterminal.view.TerminalView
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun magnifierShowsInteriorSpacesButNotLeadingTrailingOrEntirelyBlankAreas() {
        append("\r\n  ab  cd  \r\n甲  乙\r\n")
        val screen = emulator.javaClass.getMethod("getScreen").invoke(emulator)
        val hasContent = TerminalSelectionMagnifier::class.java.getDeclaredMethod(
            "hasMagnifierContent", Any::class.java,
            Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!
        ).apply { isAccessible = true }
        fun visible(row: Int, column: Int, start: Int = 0, end: Int = 10) =
            hasContent.invoke(magnifier, screen, row, column, start, end) as Boolean

        assertTrue(visible(1, 2)) // 可见文字。
        assertTrue(visible(1, 4)) // 两个单词之间的连续空格。
        assertTrue(visible(1, 5))
        assertFalse(visible(1, 0))
        assertFalse(visible(1, 1))
        assertFalse(visible(1, 8)) // 句末仅左侧有字。
        assertFalse(visible(1, 9))
        assertFalse(visible(3, 5)) // 整行空白。
        assertFalse(visible(1, 4, start = 4)) // 镜面实际取景也必须两侧都有字。
        assertFalse(visible(1, 4, end = 6))
        assertTrue(visible(2, 2)) // 中文宽字符旁的空格同样处理。
        assertTrue(visible(2, 3))
        assertFalse(visible(2, 6))
    }

    @Test
    fun selectionScrollMovesViewportBothWaysWithoutMovingSelectionOrUnpausingOutput() {
        createHistoryAndSelect()
        val selected = selectors()
        val startTop = topRow()
        val startY = pointY(selected[0])
        val listenerField = recognizer.javaClass.field("listener")
        val listener = listenerField.get(recognizer)
        val onScroll = listenerField.type.getMethod(
            "onScroll", MotionEvent::class.java, Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
        )
        motion(MotionEvent.ACTION_MOVE, 200f, 260f).useEvent {
            assertEquals(true, onScroll.invoke(listener, it, 0f, -60f))
        }
        assertEquals(startTop - 3, topRow())
        assertEquals(startY + 60, pointY(selected[0]))
        assertArrayEquals(selected, selectors())
        assertTrue(emulator.javaClass.field("isPaused").getBoolean(emulator))

        motion(MotionEvent.ACTION_MOVE, 200f, 220f).useEvent {
            onScroll.invoke(listener, it, 0f, 40f)
        }
        assertEquals(startTop - 1, topRow())
        assertArrayEquals(selected, selectors())
        assertTrue(controller.javaClass.getMethod("isActive").invoke(controller) as Boolean)
    }

    @Test
    fun selectionScrollStaysLocalEvenWhenTerminalMouseTrackingIsEnabled() {
        append("\u001b[?1000h")
        assertTrue(emulator.javaClass.getMethod("isMouseTrackingActive").invoke(emulator) as Boolean)
        createHistoryAndSelect()
        val selected = selectors()
        val listenerField = recognizer.javaClass.field("listener")
        val onScroll = listenerField.type.getMethod(
            "onScroll", MotionEvent::class.java, Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
        )
        motion(MotionEvent.ACTION_MOVE, 200f, 260f).useEvent {
            onScroll.invoke(listenerField.get(recognizer), it, 0f, -60f)
        }
        assertEquals(-3, topRow())
        assertArrayEquals(selected, selectors())
        assertTrue(emulator.javaClass.field("isPaused").getBoolean(emulator))
    }

    @Test
    fun sameFingerCanScrollAfterLongPressAndFreshGesturesDoNotReuseScrollRemainder() {
        append("\r\n" + (0 until 100).joinToString("\r\n") { "row$it" })
        startSelection(25f, 205f)
        val selected = selectors()
        // Android 的 GestureDetector 长按后不再调用 onScroll，触摸路径必须单独支持。
        motion(MotionEvent.ACTION_MOVE, 25f, 265f).useEvent { terminal.dispatchTouchEvent(it) }
        assertEquals(-3, topRow())
        assertArrayEquals(selected, selectors())
        motion(MotionEvent.ACTION_UP, 25f, 265f).useEvent { terminal.dispatchTouchEvent(it) }

        val listenerField = recognizer.javaClass.field("listener")
        val onScroll = listenerField.type.getMethod(
            "onScroll", MotionEvent::class.java, Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
        )
        repeat(2) {
            motion(MotionEvent.ACTION_DOWN, 200f, 200f).useEvent { terminal.dispatchTouchEvent(it) }
            motion(MotionEvent.ACTION_MOVE, 200f, 210f).useEvent {
                onScroll.invoke(listenerField.get(recognizer), it, 0f, -10f)
            }
            motion(MotionEvent.ACTION_CANCEL, 200f, 210f).useEvent { terminal.dispatchTouchEvent(it) }
        }
        assertEquals(-3, topRow())
        assertArrayEquals(selected, selectors())
    }

    @Test
    fun selectionScrollClampsAtHistoryBoundsAndFlingStopsOnNewTouchOrDisposal() {
        createHistoryAndSelect()
        val selected = selectors()
        val listenerField = recognizer.javaClass.field("listener")
        val onScroll = listenerField.type.getMethod(
            "onScroll", MotionEvent::class.java, Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
        )
        motion(MotionEvent.ACTION_MOVE, 200f, 260f).useEvent {
            onScroll.invoke(listenerField.get(recognizer), it, 0f, -100000f)
        }
        val screen = emulator.javaClass.getMethod("getScreen").invoke(emulator)
        val historyRows = screen.javaClass.getMethod("getActiveTranscriptRows").invoke(screen) as Int
        assertEquals(-historyRows, topRow())
        motion(MotionEvent.ACTION_MOVE, 200f, 200f).useEvent {
            onScroll.invoke(listenerField.get(recognizer), it, 0f, 100000f)
        }
        assertEquals(0, topRow())

        val onFling = listenerField.type.getMethod(
            "onFling", MotionEvent::class.java, Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
        )
        val scroller = TerminalSelectionMagnifier::class.java.field("selectionScroller").get(magnifier) as Scroller
        fun fling() {
            motion(MotionEvent.ACTION_UP, 200f, 260f).useEvent {
                onFling.invoke(listenerField.get(recognizer), it, 0f, 4000f)
            }
            assertFalse(scroller.isFinished)
            assertTrue(scroller.finalY in -historyRows until 0)
        }
        fling()
        motion(MotionEvent.ACTION_DOWN, 200f, 260f).useEvent { terminal.dispatchTouchEvent(it) }
        assertTrue(scroller.isFinished)
        fling()
        magnifier!!.dispose()
        magnifier = null
        assertTrue(scroller.isFinished)
        assertArrayEquals(selected, selectors())
        assertTrue(emulator.javaClass.field("isPaused").getBoolean(emulator))
    }

    @Test
    fun fullScreenSwipeAfterSelectionSendsWheelAndSelectionFollowsProgramRedrawBothWays() {
        selectInFullScreen()
        val text = selectedText()
        swipe(200f, 260f)
        val up = readProgramInput()
        assertTrue("Full-screen application must receive wheel-up: $up", up.contains("\u001b[<64;"))
        assertFalse(emulator.javaClass.field("isPaused").getBoolean(emulator))
        assertEquals(0, topRow()) // 备用屏没有本地回滚区。

        drawFullScreen(-3)
        terminal.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(13, selectors()[0])
        assertEquals(text, selectedText())
        assertTrue(controller.javaClass.getMethod("isActive").invoke(controller) as Boolean)

        swipe(260f, 200f)
        val down = readProgramInput()
        assertTrue("Full-screen application must receive wheel-down: $down", down.contains("\u001b[<65;"))
        drawFullScreen(0)
        terminal.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(10, selectors()[0])
        assertEquals(text, selectedText())
    }

    @Test
    fun fullScreenLongPressWithoutLiftingAlsoSendsExactlyOneScrollAndOutputIsNotFrozen() {
        selectInFullScreen(lift = false)
        motion(MotionEvent.ACTION_MOVE, 25f, 265f).useEvent { terminal.dispatchTouchEvent(it) }
        val sent = readProgramInput()
        assertEquals(3, Regex("\u001b\\[<64;").findAll(sent).count())
        assertFalse(emulator.javaClass.field("isPaused").getBoolean(emulator))
        drawFullScreen(-3)
        terminal.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(13, selectors()[0])
        assertTrue(controller.javaClass.getMethod("isActive").invoke(controller) as Boolean)
        motion(MotionEvent.ACTION_UP, 25f, 265f).useEvent { terminal.dispatchTouchEvent(it) }
    }

    @Test
    fun fullScreenWithoutMouseTrackingUsesNormalArrowScrollAndCanRedraw() {
        selectInFullScreen(mouse = false)
        swipe(200f, 260f)
        assertTrue(readProgramInput().contains("\u001b[A"))
        assertFalse(emulator.javaClass.field("isPaused").getBoolean(emulator))
        drawFullScreen(-3)
        terminal.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(13, selectors()[0])
    }

    @Test
    fun fullScreenMultilineSelectionKeepsItsTextAndColumnsWhenProgramScrolls() {
        selectInFullScreen()
        controller.javaClass.field("selectionEndRow").setInt(controller, 12)
        controller.javaClass.field("selectionEndCol").setInt(controller, 7)
        val selected = selectors()
        val text = selectedText()
        swipe(200f, 260f)
        drawFullScreen(-3)
        terminal.viewTreeObserver.dispatchOnPreDraw()
        assertArrayEquals(intArrayOf(13, 15, selected[2], selected[3]), selectors())
        assertEquals(text, selectedText())
    }

    @Test
    fun fullScreenLongPressScrollContinuesIfOriginalSelectionLeavesScreen() {
        selectInFullScreen(lift = false)
        motion(MotionEvent.ACTION_MOVE, 25f, 265f).useEvent { terminal.dispatchTouchEvent(it) }
        readProgramInput()
        drawFullScreen(100)
        terminal.viewTreeObserver.dispatchOnPreDraw()
        assertFalse(controller.javaClass.getMethod("isActive").invoke(controller) as Boolean)
        motion(MotionEvent.ACTION_MOVE, 25f, 325f).useEvent { terminal.dispatchTouchEvent(it) }
        assertTrue(readProgramInput().contains("\u001b[<64;"))
        assertFalse(emulator.javaClass.field("isPaused").getBoolean(emulator))
        motion(MotionEvent.ACTION_UP, 25f, 325f).useEvent { terminal.dispatchTouchEvent(it) }
    }

    @Test
    fun fullScreenRedrawClearsSelectionWhenOriginalTextIsGoneOrAmbiguous() {
        selectInFullScreen()
        swipe(200f, 260f)
        drawFullScreen(100)
        terminal.viewTreeObserver.dispatchOnPreDraw()
        assertFalse(controller.javaClass.getMethod("isActive").invoke(controller) as Boolean)
        assertFalse(emulator.javaClass.field("isPaused").getBoolean(emulator))

        drawFullScreen(0)
        startSelection(25f, 205f)
        motion(MotionEvent.ACTION_UP, 25f, 205f).useEvent { terminal.dispatchTouchEvent(it) }
        swipe(200f, 260f)
        append("\u001b[12;1H\u001b[2Kline-10 selected content")
        terminal.viewTreeObserver.dispatchOnPreDraw()
        assertFalse(controller.javaClass.getMethod("isActive").invoke(controller) as Boolean)
    }

    @Test
    fun fullScreenHandleDragFreezesTheLocatedSelectionAgainAndDisposalRemovesTracking() {
        selectInFullScreen()
        swipe(200f, 260f)
        drawFullScreen(-3)
        terminal.viewTreeObserver.dispatchOnPreDraw()
        val startHandle = controller.javaClass.field("startHandle").get(controller) as View
        motion(MotionEvent.ACTION_DOWN, 25f, 265f).useEvent { startHandle.dispatchTouchEvent(it) }
        assertTrue(emulator.javaClass.field("isPaused").getBoolean(emulator))
        assertEquals(13, selectors()[0])
        motion(MotionEvent.ACTION_UP, 25f, 265f).useEvent { startHandle.dispatchTouchEvent(it) }
        assertEquals(null, TerminalSelectionMagnifier::class.java.field("programSelection").get(magnifier))

        swipe(200f, 260f)
        assertFalse(emulator.javaClass.field("isPaused").getBoolean(emulator))
        magnifier!!.dispose()
        magnifier = null
        drawFullScreen(100)
        terminal.viewTreeObserver.dispatchOnPreDraw()
        assertSame(originalListener, recognizer.javaClass.field("listener").get(recognizer))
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
                drawTerminalSelectionFrame(source, frame, 24f, 72f, 30, 20, 1.15f, Color.BLACK, sourceRow)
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
            drawTerminalSelectionFrame(source, frame, 24f, 72f, 30, 20, 1.15f, Color.BLACK, sourceRow)
            assertEquals(1f, transform[Matrix.MSCALE_X], 0f)
            assertEquals(1f, transform[Matrix.MSCALE_Y], 0f)
            assertEquals(newColor, frame.getPixel(frame.width / 2, frame.height / 2))
            assertEquals(Color.BLACK, frame.getPixel(0, 0))
        }
        sourceRow.recycle()
        frame.recycle()
    }

    private fun selectInFullScreen(mouse: Boolean = true, lift: Boolean = true) {
        session.isRunning.value = true // 只观察写入队列，不启动真实进程。
        append("\u001b[?1049h" + if (mouse) "\u001b[?1000h\u001b[?1006h" else "")
        drawFullScreen(0)
        startSelection(25f, 205f)
        if (lift) motion(MotionEvent.ACTION_UP, 25f, 205f).useEvent { terminal.dispatchTouchEvent(it) }
    }

    private fun drawFullScreen(offset: Int) {
        val rows = emulator.javaClass.getField("rows").getInt(emulator)
        append("\u001b[2J" + (0 until rows).joinToString("") { row ->
            "\u001b[${row + 1};1Hline-${row + offset} selected content"
        })
    }

    @Suppress("UNCHECKED_CAST")
    private fun readProgramInput(): String {
        val channel = TerminalSession::class.java.field("terminalWriteChannel").get(session) as Channel<ByteArray>
        return buildString {
            while (true) append(String(channel.tryReceive().getOrNull() ?: break, Charsets.UTF_8))
        }
    }

    private fun selectedText() = controller.javaClass.getMethod("getSelectedText").invoke(controller) as String

    private fun swipe(fromY: Float, toY: Float) {
        val downTime = SystemClock.uptimeMillis()
        for ((action, y, elapsed) in listOf(
            Triple(MotionEvent.ACTION_DOWN, fromY, 0L),
            Triple(MotionEvent.ACTION_MOVE, toY, 100L),
            Triple(MotionEvent.ACTION_UP, toY, 200L)
        )) {
            MotionEvent.obtain(downTime, downTime + elapsed, action, 200f, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }.useEvent { terminal.dispatchTouchEvent(it) }
        }
    }

    private fun startSelection(x: Float, y: Float) {
        motion(MotionEvent.ACTION_DOWN, x, y).useEvent { terminal.dispatchTouchEvent(it) }
        val listenerField = recognizer.javaClass.field("listener")
        motion(MotionEvent.ACTION_DOWN, x, y).useEvent {
            listenerField.type.getMethod("onLongPress", MotionEvent::class.java)
                .invoke(listenerField.get(recognizer), it)
        }
    }

    private fun createHistoryAndSelect() {
        append("\r\n" + (0 until 100).joinToString("\r\n") { "row$it" })
        startSelection(25f, 205f)
        motion(MotionEvent.ACTION_UP, 25f, 205f).useEvent { terminal.dispatchTouchEvent(it) }
    }

    private fun selectors() = IntArray(4).also {
        controller.javaClass.getMethod("getSelectors", IntArray::class.java).invoke(controller, it)
    }

    private fun topRow() = TerminalView::class.java.methods
        .single { it.name.substringBefore('$') == "getTopRow" }.invoke(terminal) as Int

    private fun pointY(row: Int) = TerminalView::class.java.methods
        .single { it.name.substringBefore('$') == "getPointY" }.invoke(terminal, row) as Int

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
