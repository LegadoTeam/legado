package io.legado.app.ui.book.audio

import android.app.Application
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import io.legado.app.ui.book.audio.quality.ExpandedTouchDelegate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
class QualityExpandedTouchDelegateTest {
    @Test
    fun expandedTouchPreservesHorizontalPositionForLeftAndRightTaps() {
        val target = View(RuntimeEnvironment.getApplication())
        target.layout(24, 20, 276, 44) // 原进度条 24dp 高，左右 margin 24dp
        val x = FloatArray(2)
        val y = FloatArray(2)
        var index = 0
        target.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                x[index] = event.x
                y[index] = event.y
                index++
            }
            true
        }

        val delegate = ExpandedTouchDelegate(Rect(24, 12, 276, 56), target)
        for (tapX in floatArrayOf(88f, 232f)) {
            val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, tapX, 14f, 0)
            val up = MotionEvent.obtain(0, 0, MotionEvent.ACTION_UP, tapX, 14f, 0)
            assertTrue(delegate.onTouchEvent(down))
            assertTrue(delegate.onTouchEvent(up))
            down.recycle()
            up.recycle()
        }

        assertEquals(88f - 24f, x[0], 0.01f)
        assertEquals(232f - 24f, x[1], 0.01f)
        assertTrue(y.all { it in 0f..23f })
    }
}
