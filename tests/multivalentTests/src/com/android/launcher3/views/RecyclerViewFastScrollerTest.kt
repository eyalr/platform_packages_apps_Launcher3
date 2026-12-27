/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.launcher3.views

import android.animation.ObjectAnimator
import android.graphics.Canvas
import android.graphics.Point
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SmallTest
import com.android.launcher3.FastScrollRecyclerView
import com.android.launcher3.R
import com.android.launcher3.util.Executors
import com.android.launcher3.util.TestActivityContext
import com.android.launcher3.util.TestUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@SmallTest
@RunWith(AndroidJUnit4::class)
class RecyclerViewFastScrollerTest {
    @get:Rule val context = TestActivityContext()

    @Test
    fun immediateUp_skipsCloseAtMinimumWidth() {
        verifyImmediateFinish(MotionEvent.ACTION_UP)
    }

    @Test
    fun immediateCancel_skipsCloseAtMinimumWidth() {
        verifyImmediateFinish(MotionEvent.ACTION_CANCEL)
    }

    @Test
    fun openingAndClosing_changeThumbWidthWithoutInvalidatingUnchangedWidth() =
        withScroller { fixture ->
            val opening = fixture.startDrag()
            fixture.assertThumbWidth(fixture.minWidth)

            // Seek synchronously to exercise the real setter without depending on a frame
            // callback, the device's animator duration scale, or the speed of this test.
            val invalidations = fixture.scroller.invalidations
            opening.setCurrentFraction(0f)
            assertEquals(invalidations, fixture.scroller.invalidations)

            opening.end()
            fixture.assertThumbWidth(fixture.maxWidth)
            fixture.finishDrag(MotionEvent.ACTION_UP)
            val closing = checkNotNull(fixture.scroller.getWidthAnimator())
            assertNotSame(opening, closing)
            closing.end()
            fixture.assertThumbWidth(fixture.minWidth)
        }

    @Test
    fun cancelAfterWidening_reversesFromTheCurrentWidth() =
        withScroller { fixture ->
            val opening = fixture.startDrag()
            // Seek to a wider value while the opening animator remains started.
            opening.setCurrentFraction(1f)
            fixture.assertThumbWidth(fixture.maxWidth)

            fixture.finishDrag(MotionEvent.ACTION_CANCEL)
            val closing = checkNotNull(fixture.scroller.getWidthAnimator())
            assertFalse(opening.isStarted)
            assertNotSame(opening, closing)
            fixture.assertThumbWidth(fixture.maxWidth)

            closing.end()
            fixture.assertThumbWidth(fixture.minWidth)
        }

    private fun verifyImmediateFinish(action: Int) =
        withScroller { fixture ->
            val opening = fixture.startDrag()
            fixture.assertThumbWidth(fixture.minWidth)
            fixture.finishDrag(action)
            assertFalse(opening.isStarted)
            assertNull(fixture.scroller.getWidthAnimator())
            fixture.assertThumbWidth(fixture.minWidth)
        }

    private fun withScroller(block: (Fixture) -> Unit) {
        // Deliver the full gesture and assertions in one main-loop task, before vsync can pulse
        // either animator. MotionEvent timestamps pass the long-press threshold without waiting.
        TestUtil.runOnExecutorSync(Executors.MAIN_EXECUTOR) {
            val fixture = Fixture(context)
            try {
                block(fixture)
            } finally {
                fixture.scroller.getWidthAnimator()?.cancel()
                fixture.popup.animate().cancel()
            }
        }
    }

    private class Fixture(context: TestActivityContext) {
        val scroller = CountingFastScroller(context)
        val popup = TextView(context)
        val minWidth =
            context.resources.getDimensionPixelSize(R.dimen.fastscroll_track_min_width)
        val maxWidth =
            context.resources.getDimensionPixelSize(R.dimen.fastscroll_track_max_width)
        private val padding =
            context.resources.getDimensionPixelSize(R.dimen.fastscroll_thumb_padding)
        private val trackHeight = scroller.thumbHeight * 4
        private val list = TestList(context, trackHeight)
        private val downTime = SystemClock.uptimeMillis()
        private val offset = Point()

        init {
            scroller.layout(0, 0, (maxWidth + padding) * 4, trackHeight)
            scroller.setPopupView(popup)
            scroller.setRecyclerView(list)
        }

        fun startDrag(): ObjectAnimator {
            assertFalse(send(MotionEvent.ACTION_DOWN, 0))
            assertTrue(send(MotionEvent.ACTION_MOVE, 100))
            assertTrue(scroller.isDraggingThumb)
            return checkNotNull(scroller.getWidthAnimator())
        }

        fun finishDrag(action: Int) {
            assertFalse(send(action, 101))
            assertFalse(scroller.isDraggingThumb)
            assertEquals(1, list.completions)
        }

        fun assertThumbWidth(trackWidth: Int) {
            scroller.onDraw(Canvas())
            // View reports the thumb bounds that RecyclerViewFastScroller actually drew.
            // The drawing code truncates the track half-width before adding thumb padding.
            assertEquals(
                2 * (trackWidth / 2 + padding),
                scroller.systemGestureExclusionRects.single().width(),
            )
        }

        private fun send(action: Int, elapsed: Long): Boolean {
            val event = MotionEvent.obtain(downTime, downTime + elapsed, action, 1f, 0f, 0)
            try {
                return scroller.handleTouchEvent(event, offset)
            } finally {
                event.recycle()
            }
        }
    }

    private class CountingFastScroller(context: TestActivityContext) :
        RecyclerViewFastScroller(context) {
        var invalidations = 0
            private set

        override fun invalidate() {
            super.invalidate()
            invalidations++
        }
    }

    private class TestList(context: TestActivityContext, private val trackHeight: Int) :
        FastScrollRecyclerView(context) {
        var completions = 0
            private set

        override fun getScrollbarTrackHeight(): Int = trackHeight

        override fun scrollToPositionAtProgress(touchFraction: Float): CharSequence = ""

        override fun onUpdateScrollbar(dy: Int) {}

        override fun onFastScrollCompleted() {
            completions++
        }
    }
}
