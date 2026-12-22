/*
 * Copyright 2021 The Android Open Source Project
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
@file:JvmName("ViewCapture")

package androidx.test.core.view

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceView
import android.view.View
import android.view.ViewTreeObserver
import android.view.ViewTreeObserver.OnDrawListener
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.annotation.RestrictTo
import androidx.concurrent.futures.SuspendToFutureAdapter
import androidx.test.core.internal.os.HandlerExecutor
import androidx.test.internal.platform.ServiceLoaderWrapper
import androidx.test.internal.platform.os.ControlledLooper
import androidx.test.internal.platform.reflect.ReflectiveField
import androidx.test.internal.platform.reflect.ReflectiveMethod
import androidx.test.internal.util.Checks.checkState
import androidx.test.platform.graphics.HardwareRendererCompat
import com.google.common.util.concurrent.ListenableFuture
import java.util.function.Consumer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Suspend function for capturing an image of the underlying view into a [Bitmap].
 *
 * For devices below [Build.VERSION_CODES#O], the image is obtained using [View#draw]. Otherwise,
 * [PixelCopy] is used. Note when PixelCopy is used, the resulting image will be taken from the
 * View's window, then cropped to the approximate location of the View in the window. So depending
 * on window content you may see content from other View's within the resulting image.
 *
 * This method will also enable [HardwareRendererCompat#setDrawingEnabled(boolean)] if required.
 *
 * This API is primarily intended for use in lower layer libraries or frameworks. For test authors,
 * it's recommended to use Espresso's captureToBitmap action or Compose's captureToImage.
 *
 * If a rect is supplied, this will further crop locally from the bounds of the given view. For
 * example, if the given view is at (10, 10 - 30, 30) and the rect is (5, 5 - 10, 10), the final
 * bitmap will be a 5x5 bitmap that spans (15, 15 - 20, 20). This is particularly useful for
 * Compose, which only has a singular view that contains a hierarchy of nodes.
 *
 * This API must be called on the View's handler thread. If you're calling this from another
 * context, eg directly from the test thread, you can use something like
 * <pre>{@code
 *   runBlocking(view.handler.asCoroutineDispatcher()) {
 *     withTimeout(10.seconds) {
 *       view.captureToBitmap(rect)
 *     }
 *   }
 * }</pre>
 *
 * The resulting image is captured after forcing the View to redraw, and waiting for the draw to
 * operation complete. This is done as a means to improve the stability of the resulting image -
 * especially in cases where hardware rendering drawing is off initially.
 */
suspend fun View.captureToBitmap(rect: Rect? = null): Bitmap {
  checkState(isAttachedToWindow, "View must be attached to a window")
  checkState(
    handler.looper.isCurrentThread,
    "Must be called from view's handler thread. Current: ${Thread.currentThread().name}, view handler: ${handler.looper.thread.name}",
  )

  var bitmap: Bitmap? = null
  val hardwareDrawingEnabled = HardwareRendererCompat.isDrawingEnabled()
  HardwareRendererCompat.setDrawingEnabled(true)
  try {
    forceRedraw()
    bitmap = generateBitmap(rect)
  } finally {
    HardwareRendererCompat.setDrawingEnabled(hardwareDrawingEnabled)
  }

  return bitmap!!
}

private fun getControlledLooper(): ControlledLooper {
  return ServiceLoaderWrapper.loadSingleService(ControlledLooper::class.java) {
    ControlledLooper.NO_OP_CONTROLLED_LOOPER
  }
}

/** A ListenableFuture variant of captureToBitmap intended for use from Java. */
fun View.captureToBitmapAsync(rect: Rect? = null): ListenableFuture<Bitmap> {
  return SuspendToFutureAdapter.launchFuture(Dispatchers.Main) { captureToBitmap(rect) }
}

/**
 * Trigger a redraw of the given view.
 *
 * Should only be called on UI thread.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
suspend fun View.forceRedraw() {
  val viewHandler = handler
  checkState(viewHandler.looper.isCurrentThread, "Must be called from view's handler thread")
  if (!getControlledLooper().areDrawCallbacksSupported()) {
    Log.i("ViewCapture", "Skipping forceRedraw as it is not supported")
    return
  }

  val registeredViewTreeObserver = viewTreeObserver
  var drawListener: OnDrawListener? = null
  var frameCommitCallback: Runnable? = null
  try {
    return suspendCancellableCoroutine<Unit> { cont ->
      if (Build.VERSION.SDK_INT >= 29 && isHardwareAccelerated) {
        val callback = Runnable {
          Log.i("forceRedraw", "FrameCommitCallback complete")
          if (cont.isActive) {
            cont.resume(Unit)
          }
        }
        frameCommitCallback = callback
        registeredViewTreeObserver.registerFrameCommitCallback(callback)
      } else {
        val listener =
          object : OnDrawListener {
            var handled = false

            override fun onDraw() {
              if (!handled) {
                handled = true
                if (cont.isActive) {
                  cont.resume(Unit)
                }
              }
            }
          }
        drawListener = listener
        registeredViewTreeObserver.addOnDrawListener(listener)
      }
      invalidate()
    }
  } finally {
    if (Build.VERSION.SDK_INT >= 29) {
      frameCommitCallback?.let { callback ->
        unregisterFrameCommitCallback(viewHandler, registeredViewTreeObserver, callback)
      }
    }
    drawListener?.let { listener ->
      // post as async event to avoid 'cannot remove on draw listener inside of onDraw' error
      viewHandler.post {
        val observer =
          if (registeredViewTreeObserver.isAlive) registeredViewTreeObserver else viewTreeObserver
        if (observer.isAlive) {
          observer.removeOnDrawListener(listener)
        }
      }
    }
  }
}

@RequiresApi(29)
private fun View.unregisterFrameCommitCallback(
  viewHandler: Handler,
  registeredViewTreeObserver: ViewTreeObserver,
  callback: Runnable,
) {
  val unregister = Runnable {
    val observer =
      if (registeredViewTreeObserver.isAlive) registeredViewTreeObserver else viewTreeObserver
    if (observer.isAlive && observer.unregisterFrameCommitCallback(callback)) {
      Log.d("ViewCapture", "Unregistered pending FrameCommitCallback")
    }
  }
  if (viewHandler.looper.isCurrentThread) {
    unregister.run()
  } else {
    viewHandler.post(unregister)
  }
}

private suspend fun View.generateBitmap(rect: Rect? = null): Bitmap {
  val rectWidth = rect?.width() ?: width
  val rectHeight = rect?.height() ?: height
  val destBitmap = Bitmap.createBitmap(rectWidth, rectHeight, Bitmap.Config.ARGB_8888)

  return when {
    Build.VERSION.SDK_INT < 26 -> generateBitmapFromDraw(destBitmap, rect)
    Build.VERSION.SDK_INT >= 34 -> generateBitmapFromPixelCopy(destBitmap, rect)
    this is SurfaceView -> generateBitmapFromSurfaceViewPixelCopy(destBitmap, rect)
    else -> generateBitmapFromPixelCopy(this.getSurface(), destBitmap, rect)
  }
}

@RequiresApi(Build.VERSION_CODES.O)
private suspend fun SurfaceView.generateBitmapFromSurfaceViewPixelCopy(
  destBitmap: Bitmap,
  rect: Rect?,
): Bitmap {
  return suspendCancellableCoroutine<Bitmap> { cont ->
    val onCopyFinished = PixelCopy.OnPixelCopyFinishedListener { result ->
      if (result == PixelCopy.SUCCESS) {
        cont.resume(destBitmap)
      } else {
        cont.resumeWithException(RuntimeException(String.format("PixelCopy failed: %d", result)))
      }
    }
    PixelCopy.request(this, rect, destBitmap, onCopyFinished, handler)
  }
}

internal fun View.generateBitmapFromDraw(destBitmap: Bitmap, rect: Rect?): Bitmap {
  destBitmap.density = resources.displayMetrics.densityDpi
  computeScroll()
  val canvas = Canvas(destBitmap)
  canvas.translate((-scrollX).toFloat(), (-scrollY).toFloat())
  if (rect != null) {
    canvas.translate((-rect.left).toFloat(), (-rect.top).toFloat())
  }

  draw(canvas)
  return destBitmap
}

/**
 * Generates a bitmap from the given surface using [PixelCopy].
 *
 * This method is effectively the backwards compatibility version of android U's
 * [PixelCopy.ofWindow(View)], and will be called when running on Android API levels O to T.
 */
@RequiresApi(Build.VERSION_CODES.O)
private suspend fun View.generateBitmapFromPixelCopy(
  surface: Surface,
  destBitmap: Bitmap,
  rect: Rect?,
): Bitmap {
  return suspendCancellableCoroutine<Bitmap> { cont ->
    var bounds = getBoundsInSurface()
    if (rect != null) {
      bounds = Rect(rect).apply { offset(bounds.left, bounds.top) }
    }
    val onCopyFinished = PixelCopy.OnPixelCopyFinishedListener { result ->
      if (result == PixelCopy.SUCCESS) {
        cont.resume(destBitmap)
      } else {
        cont.resumeWithException(RuntimeException("PixelCopy failed: $result"))
      }
    }
    PixelCopy.request(surface, bounds, destBitmap, onCopyFinished, Handler(Looper.getMainLooper()))
  }
}

/** Returns the Rect indicating the View's coordinates within its containing window. */
private fun View.getBoundsInWindow(): Rect {
  val locationInWindow = intArrayOf(0, 0)
  getLocationInWindow(locationInWindow)
  val x = locationInWindow[0]
  val y = locationInWindow[1]
  return Rect(x, y, x + width, y + height)
}

/** Returns the Rect indicating the View's coordinates within its containing surface. */
private fun View.getBoundsInSurface(): Rect {
  val locationInSurface = intArrayOf(0, 0)
  if (Build.VERSION.SDK_INT < 29) {
    reflectivelyGetLocationInSurface(locationInSurface)
  } else {
    getLocationInSurface(locationInSurface)
  }
  val x = locationInSurface[0]
  val y = locationInSurface[1]
  val bounds = Rect(x, y, x + width, y + height)

  Log.d("ViewCapture", "getBoundsInSurface $bounds")

  return bounds
}

private fun View.getSurface(): Surface {
  // copy the implementation of API 34's PixelCopy.ofWindow to get the surface from view
  val viewRootImpl = ReflectiveMethod<Any>(View::class.java, "getViewRootImpl").invoke(this)
  return ReflectiveField<Surface>("android.view.ViewRootImpl", "mSurface").get(viewRootImpl)
}

/**
 * The backwards compatible version of API 29's [View.getLocationInSurface].
 *
 * It makes a best effort attempt to replicate the API 29 logic.
 */
@SuppressLint("NewApi")
private fun View.reflectivelyGetLocationInSurface(locationInSurface: IntArray) {
  // copy the implementation of API 29+ getLocationInSurface
  getLocationInWindow(locationInSurface)
  if (Build.VERSION.SDK_INT < 28) {
    val viewRootImpl = ReflectiveMethod<Any>(View::class.java, "getViewRootImpl").invoke(this)
    val windowAttributes =
      ReflectiveField<WindowManager.LayoutParams>("android.view.ViewRootImpl", "mWindowAttributes")
        .get(viewRootImpl)
    val surfaceInsets =
      ReflectiveField<Rect>(WindowManager.LayoutParams::class.java, "surfaceInsets")
        .get(windowAttributes)
    locationInSurface[0] += surfaceInsets.left
    locationInSurface[1] += surfaceInsets.top
  } else {
    // ART restrictions introduced in API 29 disallow reflective access to mWindowAttributes
    Log.w(
      "ViewCapture",
      "Could not calculate offset of view in surface on API 28, resulting image may have incorrect positioning",
    )
  }
}

@RequiresApi(34)
private suspend fun View.generateBitmapFromPixelCopy(
  destBitmap: Bitmap,
  rect: Rect? = null,
): Bitmap {
  val boundsInWindow = getBoundsInWindow()
  val sourceRect =
    if (rect != null) {
      Rect(rect).apply { offset(boundsInWindow.left, boundsInWindow.top) }
    } else {
      boundsInWindow
    }
  return suspendCancellableCoroutine<Bitmap> { cont ->
    val request =
      PixelCopy.Request.Builder.ofWindow(this)
        .setSourceRect(sourceRect)
        .setDestinationBitmap(destBitmap)
        .build()
    val onCopyFinished =
      Consumer<PixelCopy.Result> { result ->
        if (result.status == PixelCopy.SUCCESS) {
          cont.resume(result.bitmap)
        } else {
          cont.resumeWithException(
            RuntimeException("PixelCopy failed with status code: ${result.status}")
          )
        }
      }
    PixelCopy.request(request, HandlerExecutor(handler), onCopyFinished)
  }
}
