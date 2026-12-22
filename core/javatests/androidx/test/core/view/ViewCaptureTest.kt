/*
 * Copyright 2026 The Android Open Source Project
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
package androidx.test.core.view

import android.os.Build
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.testing.UiActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry.getInstrumentation
import androidx.test.platform.graphics.HardwareRendererCompat
import com.google.common.truth.Truth.assertThat
import java.lang.ref.WeakReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

/** Instrumentation tests for [ViewCapture]. */
@RunWith(AndroidJUnit4::class)
class ViewCaptureTest {

  @Test
  fun forceRedraw_completes() {
    val hardwareDrawingEnabled = HardwareRendererCompat.isDrawingEnabled()
    HardwareRendererCompat.setDrawingEnabled(true)
    try {
      ActivityScenario.launch(UiActivity::class.java).use { scenario ->
        lateinit var decorView: View
        scenario.onActivity { activity -> decorView = activity.window.decorView }

        runBlocking(decorView.handler.asCoroutineDispatcher()) {
          withTimeout(5.seconds) { decorView.forceRedraw() }
        }
      }
    } finally {
      HardwareRendererCompat.setDrawingEnabled(hardwareDrawingEnabled)
    }
  }

  @Test
  fun forceRedraw_canceledOnStoppedActivity_releasesContinuation() {
    val hardwareDrawingEnabled = HardwareRendererCompat.isDrawingEnabled()
    HardwareRendererCompat.setDrawingEnabled(true)
    try {
      ActivityScenario.launch(UiActivity::class.java).use { scenario ->
        lateinit var decorView: View
        scenario.onActivity { activity -> decorView = activity.window.decorView }
        scenario.moveToState(Lifecycle.State.CREATED)

        getInstrumentation().runOnMainSync {
          assertThat(decorView.isAttachedToWindow).isTrue()
          if (Build.VERSION.SDK_INT >= 29) {
            assertThat(decorView.isHardwareAccelerated).isTrue()
          }
        }

        val sentinelRef = forceRedrawWithTimeoutAndReturnSentinelRef(decorView)

        // Drain the main looper so any posted listener cleanup runs before checking GC.
        getInstrumentation().runOnMainSync {}
        awaitGarbageCollection(sentinelRef)

        assertThat(sentinelRef.get()).isNull()
        // Keep decorView live until after the retention assertion so ViewTreeObserver stays alive.
        assertThat(decorView.viewTreeObserver.isAlive).isTrue()
      }
    } finally {
      HardwareRendererCompat.setDrawingEnabled(hardwareDrawingEnabled)
    }
  }

  @Test
  fun forceRedraw_canceledAfterViewDetached_releasesContinuation() {
    val hardwareDrawingEnabled = HardwareRendererCompat.isDrawingEnabled()
    HardwareRendererCompat.setDrawingEnabled(true)
    try {
      ActivityScenario.launch(UiActivity::class.java).use { scenario ->
        lateinit var decorView: View
        lateinit var contentView: ViewGroup
        lateinit var childView: View
        scenario.onActivity { activity ->
          decorView = activity.window.decorView
          contentView = activity.findViewById(android.R.id.content)
          childView = View(activity)
          contentView.addView(childView)
        }
        scenario.moveToState(Lifecycle.State.CREATED)

        getInstrumentation().runOnMainSync {
          assertThat(childView.isAttachedToWindow).isTrue()
          if (Build.VERSION.SDK_INT >= 29) {
            assertThat(childView.isHardwareAccelerated).isTrue()
          }
        }

        val sentinelRef = forceRedrawDetachAndCancelAndReturnSentinelRef(contentView, childView)

        getInstrumentation().runOnMainSync {}
        awaitGarbageCollection(sentinelRef)

        assertThat(sentinelRef.get()).isNull()
        assertThat(decorView.viewTreeObserver.isAlive).isTrue()
      }
    } finally {
      HardwareRendererCompat.setDrawingEnabled(hardwareDrawingEnabled)
    }
  }

  private fun forceRedrawWithTimeoutAndReturnSentinelRef(view: View): WeakReference<Any> {
    val sentinel = Any()
    val sentinelRef = WeakReference(sentinel)
    val dispatcher = view.handler.asCoroutineDispatcher()
    assertThrows(TimeoutCancellationException::class.java) {
      runBlocking(dispatcher) {
        withTimeout(200.milliseconds) {
          view.forceRedraw()
          // Capture sentinel in the continuation so it stays strongly reachable if the
          // ViewTreeObserver callback is leaked.
          checkNotNull(sentinel)
        }
      }
    }
    return sentinelRef
  }

  private fun forceRedrawDetachAndCancelAndReturnSentinelRef(
    parent: ViewGroup,
    childView: View,
  ): WeakReference<Any> {
    val sentinel = Any()
    val sentinelRef = WeakReference(sentinel)
    val dispatcher = childView.handler.asCoroutineDispatcher()
    runBlocking(dispatcher) {
      val job =
        launch(start = CoroutineStart.UNDISPATCHED) {
          childView.forceRedraw()
          checkNotNull(sentinel)
        }
      parent.removeView(childView)
      assertThat(childView.isAttachedToWindow).isFalse()
      job.cancelAndJoin()
    }
    return sentinelRef
  }

  private fun awaitGarbageCollection(ref: WeakReference<*>) {
    for (attempt in 0 until 20) {
      if (ref.get() == null) {
        return
      }
      Runtime.getRuntime().gc()
      System.runFinalization()
      Runtime.getRuntime().gc()
      if (ref.get() == null) {
        return
      }
      Thread.sleep(50)
    }
  }
}
