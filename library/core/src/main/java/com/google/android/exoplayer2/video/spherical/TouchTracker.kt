/*
 * Copyright (C) 2018 The Android Open Source Project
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
package com.google.android.exoplayer2.video.spherical

import android.content.Context
import android.graphics.PointF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import androidx.annotation.BinderThread

/**
 * Basic touch input system.
 *
 * <p>Mixing touch input and gyro input results in a complicated UI so this should be used
 * carefully. This touch system implements a basic (X, Y) -> (yaw, pitch) transform. This works for
 * basic UI but fails in edge cases where the user tries to drag scene up or down. There is no good
 * UX solution for this. The least bad solution is to disable pitch manipulation and only let the
 * user adjust yaw. This example tries to limit the awkwardness by restricting pitch manipulation to
 * +/- 45 degrees.
 *
 * <p>It is also important to get the order of operations correct. To match what users expect, touch
 * interaction manipulates the scene by rotating the world by the yaw offset and tilting the camera
 * by the pitch offset. If the order of operations is incorrect, the sensors & touch rotations will
 * have strange interactions. The roll of the phone is also tracked so that the x & y are correctly
 * mapped to yaw & pitch no matter how the user holds their phone.
 *
 * <p>This class doesn't handle any scrolling inertia but Android's
 * com.google.vr.sdk.widgets.common.TouchTracker.FlingGestureListener can be used with this code for
 * a nicer UI. An even more advanced UI would reproject the user's touch point into 3D and drag the
 * Mesh as the user moves their finger. However, that requires quaternion interpolation.
 */
internal class TouchTracker(
  context: Context,
  private val listener: Listener,
  private val pxPerDegrees: Float,
) : GestureDetector.SimpleOnGestureListener(), View.OnTouchListener, OrientationListener.Listener {

  interface Listener {
    fun onScrollChange(scrollOffsetDegrees: PointF)

    fun onSingleTapUp(event: MotionEvent): Boolean {
      return false
    }
  }

  // With every touch event, update the accumulated degrees offset by the new pixel amount.
  private val previousTouchPointPx: PointF = PointF()
  private val accumulatedTouchOffsetDegrees: PointF = PointF()

  private val gestureDetector: GestureDetector = GestureDetector(context, this)

  // The conversion from touch to yaw & pitch requires compensating for device roll. This is set
  // on the sensor thread and read on the UI thread.
  @Volatile
  private var roll: Float = SphericalGLSurfaceView.UPRIGHT_ROLL

  /**
   * Converts ACTION_MOVE events to pitch & yaw events while compensating for device roll.
   *
   * @return true if we handled the event
   */
  override fun onTouch(v: View, event: MotionEvent): Boolean {
    return gestureDetector.onTouchEvent(event)
  }

  override fun onDown(e: MotionEvent): Boolean {
    // Initialize drag gesture.
    previousTouchPointPx.set(e.x, e.y)
    return true
  }

  override fun onScroll(
    e1: MotionEvent,
    e2: MotionEvent,
    distanceX: Float,
    distanceY: Float,
  ): Boolean {
    // Calculate the touch delta in screen space.
    val touchX = (e2.x - previousTouchPointPx.x) / pxPerDegrees
    val touchY = (e2.y - previousTouchPointPx.y) / pxPerDegrees
    previousTouchPointPx.set(e2.x, e2.y)

    val r = roll // Copy volatile state.
    val cr = Math.cos(r.toDouble()).toFloat()
    val sr = Math.sin(r.toDouble()).toFloat()
    // To convert from screen space to the 3D space, we need to adjust the drag vector based
    // on the roll of the phone. This is standard rotationMatrix(roll) * vector math but has
    // an inverted y-axis due to the screen-space coordinates vs GL coordinates.
    // Handle yaw.
    accumulatedTouchOffsetDegrees.x -= cr * touchX - sr * touchY
    // Handle pitch and limit it to 45 degrees.
    accumulatedTouchOffsetDegrees.y += sr * touchX + cr * touchY
    accumulatedTouchOffsetDegrees.y =
      Math.max(-MAX_PITCH_DEGREES, Math.min(MAX_PITCH_DEGREES, accumulatedTouchOffsetDegrees.y))

    listener.onScrollChange(accumulatedTouchOffsetDegrees)
    return true
  }

  override fun onSingleTapUp(e: MotionEvent): Boolean {
    return listener.onSingleTapUp(e)
  }

  @BinderThread
  override fun onOrientationChange(deviceOrientationMatrix: FloatArray, deviceRoll: Float) {
    // We compensate for roll by rotating in the opposite direction.
    this.roll = -deviceRoll
  }

  companion object {
    // Touch input won't change the pitch beyond +/- 45 degrees. This reduces awkward situations
    // where the touch-based pitch and gyro-based pitch interact badly near the poles.
    const val MAX_PITCH_DEGREES: Float = 45f
  }
}
