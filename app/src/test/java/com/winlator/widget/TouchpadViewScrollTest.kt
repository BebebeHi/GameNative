package com.winlator.widget

import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import com.winlator.winhandler.MouseEventFlags
import com.winlator.winhandler.WinHandler
import com.winlator.xserver.Pointer
import com.winlator.xserver.XServer
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifySequence
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TouchpadViewScrollTest {
    private fun scrollEvent(
        vscroll: Float,
        hscroll: Float = 0f,
        eventTime: Long = 100L,
    ): MotionEvent {
        val props = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            },
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                x = 10f
                y = 10f
                setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll)
                setAxisValue(MotionEvent.AXIS_HSCROLL, hscroll)
            },
        )
        return MotionEvent.obtain(
            eventTime,
            eventTime,
            MotionEvent.ACTION_SCROLL,
            1,
            props,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_MOUSE,
            0,
        )
    }

    private fun createView(
        relativeMouse: Boolean,
        withInputSink: Boolean = false,
    ): Triple<TouchpadView, XServer, WinHandler> {
        val winHandler = mockk<WinHandler>(relaxed = true)
        val sink = if (withInputSink) mockk<XServer.InputEventSink>(relaxed = true) else null
        val xServer = mockk<XServer>(relaxed = true)
        every { xServer.isRelativeMouseMovement() } returns relativeMouse
        every { xServer.getWinHandler() } returns winHandler
        every { xServer.getInputEventSink() } returns sink
        val view = TouchpadView(ApplicationProvider.getApplicationContext(), xServer, true)
        return Triple(view, xServer, winHandler)
    }

    @Test
    fun `relative mouse scroll emits one wheel event per tick`() {
        val (view, _, winHandler) = createView(relativeMouse = true)
        val ev = scrollEvent(vscroll = 3.0f)
        try {
            assertTrue(view.onExternalMouseEvent(ev))
        } finally {
            ev.recycle()
        }

        verify(exactly = 3) { winHandler.mouseEvent(MouseEventFlags.WHEEL, 0, 0, 1) }
        verify(exactly = 0) { winHandler.mouseEvent(MouseEventFlags.WHEEL, 0, 0, 3) }
    }

    @Test
    fun `negative multi-tick relative scroll emits individual minus-one ticks`() {
        val (view, _, winHandler) = createView(relativeMouse = true)
        val ev = scrollEvent(vscroll = -2.7f)
        try {
            assertTrue(view.onExternalMouseEvent(ev))
        } finally {
            ev.recycle()
        }

        verify(exactly = 2) { winHandler.mouseEvent(MouseEventFlags.WHEEL, 0, 0, -1) }
        verify(exactly = 0) { winHandler.mouseEvent(MouseEventFlags.WHEEL, 0, 0, -2) }
    }

    @Test
    fun `batched scroll history samples are processed in order before current sample`() {
        val (view, _, winHandler) = createView(relativeMouse = true)
        val batch = scrollEvent(vscroll = 0.6f, eventTime = 100L)
        val sample2 = MotionEvent.PointerCoords().apply {
            x = 10f
            y = 10f
            setAxisValue(MotionEvent.AXIS_VSCROLL, 0.6f)
        }
        val sample3 = MotionEvent.PointerCoords().apply {
            x = 10f
            y = 10f
            setAxisValue(MotionEvent.AXIS_VSCROLL, -1.4f)
        }
        batch.addBatch(110L, arrayOf(sample2), 0)
        batch.addBatch(120L, arrayOf(sample3), 0)
        try {
            assertTrue(view.onExternalMouseEvent(batch))
        } finally {
            batch.recycle()
        }

        // Samples: +0.6 (rem +0.6), +0.6 (emits +1, rem +0.2), -1.4 (resets rem, emits -1, rem -0.4)
        verifySequence {
            winHandler.mouseEvent(MouseEventFlags.WHEEL, 0, 0, 1)
            winHandler.mouseEvent(MouseEventFlags.WHEEL, 0, 0, -1)
        }
    }

    @Test
    fun `gamescope input sink receives per-tick scroll buttons even in relative mode`() {
        val (view, xServer, winHandler) = createView(relativeMouse = true, withInputSink = true)
        val ev = scrollEvent(vscroll = -2.0f, hscroll = 2.0f)
        try {
            assertTrue(view.onExternalMouseEvent(ev))
        } finally {
            ev.recycle()
        }

        verify(exactly = 0) { winHandler.mouseEvent(MouseEventFlags.WHEEL, any(), any(), any()) }
        verify(exactly = 2) { xServer.injectPointerButtonPress(Pointer.Button.BUTTON_SCROLL_DOWN) }
        verify(exactly = 2) { xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_SCROLL_DOWN) }
        verify(exactly = 2) { xServer.injectPointerButtonPress(Pointer.Button.BUTTON_SCROLL_CLICK_RIGHT) }
        verify(exactly = 2) { xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_SCROLL_CLICK_RIGHT) }
    }

    @Test
    fun `uncaptured external mouse scroll is forwarded via onGenericMotionEvent`() {
        val (view, xServer, _) = createView(relativeMouse = false)
        val ev = scrollEvent(vscroll = 1.0f)
        try {
            assertTrue(view.onGenericMotionEvent(ev))
        } finally {
            ev.recycle()
        }

        verify(exactly = 1) { xServer.injectPointerButtonPress(Pointer.Button.BUTTON_SCROLL_UP) }
        verify(exactly = 1) { xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_SCROLL_UP) }
    }

    @Test
    fun `fractional scroll accumulates and resets on sign reversal`() {
        val (view, _, winHandler) = createView(relativeMouse = true)
        val e1 = scrollEvent(vscroll = 0.6f, eventTime = 100L)
        val e2 = scrollEvent(vscroll = -0.7f, eventTime = 110L)
        val e3 = scrollEvent(vscroll = -0.5f, eventTime = 120L)
        try {
            view.onExternalMouseEvent(e1)
            view.onExternalMouseEvent(e2)
            view.onExternalMouseEvent(e3)
        } finally {
            e1.recycle()
            e2.recycle()
            e3.recycle()
        }

        verify(exactly = 0) { winHandler.mouseEvent(MouseEventFlags.WHEEL, 0, 0, 1) }
        verify(exactly = 1) { winHandler.mouseEvent(MouseEventFlags.WHEEL, 0, 0, -1) }
    }
}
