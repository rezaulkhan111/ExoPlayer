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
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorManager
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import androidx.annotation.AnyThread
import androidx.annotation.BinderThread
import androidx.annotation.UiThread
import androidx.annotation.VisibleForTesting
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.GlUtil
import com.google.android.exoplayer2.util.Util
import com.google.android.exoplayer2.video.VideoFrameMetadataListener
import java.util.concurrent.CopyOnWriteArrayList
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Renders a GL scene in a non-VR Activity that is affected by phone orientation and touch input.
 *
 * <p>The two input components are the TYPE_GAME_ROTATION_VECTOR Sensor and a TouchListener. The GL
 * renderer combines these two inputs to render a scene with the appropriate camera orientation.
 *
 * <p>The primary complexity in this class is related to the various rotations. It is important to
 * apply the touch and sensor rotations in the correct order or the user's touch manipulations won't
 * match what they expect.
 */
class SphericalGLSurfaceView @JvmOverloads constructor(
  context: Context,
  attributeSet: AttributeSet? = null,
) : GLSurfaceView(context, attributeSet) {

  /** Listener for the [Surface] to which video frames should be rendered. */
  interface VideoSurfaceListener {
    /** Called when the [Surface] to which video frames should be rendered is created. */
    fun onVideoSurfaceCreated(surface: Surface)

    /** Called when the [Surface] to which video frames should be rendered is destroyed. */
    fun onVideoSurfaceDestroyed(surface: Surface)
  }

  private val videoSurfaceListeners: CopyOnWriteArrayList<VideoSurfaceListener> =
    CopyOnWriteArrayList()
  private val mainHandler: Handler = Handler(Looper.getMainLooper())
  private val sensorManager: SensorManager =
    Assertions.checkNotNull(context.getSystemService(Context.SENSOR_SERVICE) as SensorManager?)!!
  private val orientationSensor: Sensor?
  private val orientationListener: OrientationListener
  private val touchTracker: TouchTracker
  private val scene: SceneRenderer = SceneRenderer()

  private var surfaceTexture: SurfaceTexture? = null
  private var surface: Surface? = null
  private var useSensorRotation: Boolean = true
  private var isStarted: Boolean = false
  private var isOrientationListenerRegistered: Boolean = false

  init {
    var orientationSensor: Sensor? = null
    if (Util.SDK_INT >= 18) {
      // TYPE_GAME_ROTATION_VECTOR is the easiest sensor since it handles all the complex math for
      // fusion. It's used instead of TYPE_ROTATION_VECTOR since the latter uses the magnetometer on
      // devices. When used indoors, the magnetometer can take some time to settle depending on the
      // device and amount of metal in the environment.
      orientationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    }
    if (orientationSensor == null) {
      orientationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    }
    this.orientationSensor = orientationSensor

    val renderer = Renderer(scene)

    touchTracker = TouchTracker(context, renderer, PX_PER_DEGREES)
    val windowManager =
      Assertions.checkNotNull(context.getSystemService(Context.WINDOW_SERVICE) as WindowManager?)!!
    val display = Assertions.checkNotNull(windowManager.defaultDisplay)!!
    orientationListener = OrientationListener(display, touchTracker, renderer)

    setEGLContextClientVersion(2)
    setRenderer(renderer)
    setOnTouchListener(touchTracker)
  }

  /**
   * Adds a [VideoSurfaceListener].
   *
   * @param listener The listener to add.
   */
  fun addVideoSurfaceListener(listener: VideoSurfaceListener) {
    videoSurfaceListeners.add(listener)
  }

  /**
   * Removes a [VideoSurfaceListener].
   *
   * @param listener The listener to remove.
   */
  fun removeVideoSurfaceListener(listener: VideoSurfaceListener) {
    videoSurfaceListeners.remove(listener)
  }

  /**
   * Returns the [Surface] to which video frames should be rendered, or `null` if it has
   * not been created.
   */
  fun getVideoSurface(): Surface? = surface

  /** Returns the [VideoFrameMetadataListener] that should be registered during playback. */
  fun getVideoFrameMetadataListener(): VideoFrameMetadataListener = scene

  /** Returns the [CameraMotionListener] that should be registered during playback. */
  fun getCameraMotionListener(): CameraMotionListener = scene

  /**
   * Sets the default stereo mode. If the played video doesn't contain a stereo mode the default one
   * is used.
   *
   * @param stereoMode A [C.StereoMode] value.
   */
  fun setDefaultStereoMode(stereoMode: Int) {
    scene.setDefaultStereoMode(stereoMode)
  }

  /** Sets whether to use the orientation sensor for rotation (if available). */
  fun setUseSensorRotation(useSensorRotation: Boolean) {
    this.useSensorRotation = useSensorRotation
    updateOrientationListenerRegistration()
  }

  override fun onResume() {
    super.onResume()
    isStarted = true
    updateOrientationListenerRegistration()
  }

  override fun onPause() {
    isStarted = false
    updateOrientationListenerRegistration()
    super.onPause()
  }

  override fun onDetachedFromWindow() {
    // This call stops GL thread.
    super.onDetachedFromWindow()

    // Post to make sure we occur in order with any onSurfaceTextureAvailable calls.
    mainHandler.post {
      val oldSurface = surface
      if (oldSurface != null) {
        for (videoSurfaceListener in videoSurfaceListeners) {
          videoSurfaceListener.onVideoSurfaceDestroyed(oldSurface)
        }
      }
      releaseSurface(surfaceTexture, oldSurface)
      surfaceTexture = null
      surface = null
    }
  }

  private fun updateOrientationListenerRegistration() {
    val enabled = useSensorRotation && isStarted
    if (orientationSensor == null || enabled == isOrientationListenerRegistered) {
      return
    }
    if (enabled) {
      sensorManager.registerListener(
        orientationListener, orientationSensor, SensorManager.SENSOR_DELAY_FASTEST,
      )
    } else {
      sensorManager.unregisterListener(orientationListener)
    }
    isOrientationListenerRegistered = enabled
  }

  // Called on GL thread.
  private fun onSurfaceTextureAvailable(newSurfaceTexture: SurfaceTexture) {
    mainHandler.post {
      val oldSurfaceTexture = surfaceTexture
      val oldSurface = surface
      val newSurface = Surface(newSurfaceTexture)
      surfaceTexture = newSurfaceTexture
      surface = newSurface
      for (videoSurfaceListener in videoSurfaceListeners) {
        videoSurfaceListener.onVideoSurfaceCreated(newSurface)
      }
      releaseSurface(oldSurfaceTexture, oldSurface)
    }
  }

  /**
   * Standard GL Renderer implementation. The notable code is the matrix multiplication in
   * onDrawFrame and updatePitchMatrix.
   */
  @VisibleForTesting
  internal inner class Renderer(private val scene: SceneRenderer) :
    GLSurfaceView.Renderer, TouchTracker.Listener, OrientationListener.Listener {

    private val projectionMatrix = FloatArray(16)
    private val viewProjectionMatrix = FloatArray(16)
    private val deviceOrientationMatrix = FloatArray(16)
    private val touchPitchMatrix = FloatArray(16)
    private val touchYawMatrix = FloatArray(16)
    private var touchPitch = 0f
    private var deviceRoll = 0f
    private val viewMatrix = FloatArray(16)
    private val tempMatrix = FloatArray(16)

    init {
      GlUtil.setToIdentity(deviceOrientationMatrix)
      GlUtil.setToIdentity(touchPitchMatrix)
      GlUtil.setToIdentity(touchYawMatrix)
      deviceRoll = UPRIGHT_ROLL
    }

    @Synchronized
    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
      onSurfaceTextureAvailable(scene.init())
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
      GLES20.glViewport(0, 0, width, height)
      val aspect = width.toFloat() / height
      val fovY = calculateFieldOfViewInYDirection(aspect)
      Matrix.perspectiveM(projectionMatrix, 0, fovY, aspect, Z_NEAR, Z_FAR)
    }

    override fun onDrawFrame(gl: GL10?) {
      synchronized(this) {
        Matrix.multiplyMM(tempMatrix, 0, deviceOrientationMatrix, 0, touchYawMatrix, 0)
        Matrix.multiplyMM(viewMatrix, 0, touchPitchMatrix, 0, tempMatrix, 0)
      }

      Matrix.multiplyMM(viewProjectionMatrix, 0, projectionMatrix, 0, viewMatrix, 0)
      scene.drawFrame(viewProjectionMatrix, /* rightEye= */ false)
    }

    @BinderThread
    @Synchronized
    override fun onOrientationChange(deviceOrientationMatrix: FloatArray, deviceRoll: Float) {
      System.arraycopy(
        deviceOrientationMatrix,
        0,
        this.deviceOrientationMatrix,
        0,
        this.deviceOrientationMatrix.size,
      )
      this.deviceRoll = -deviceRoll
      updatePitchMatrix()
    }

    @AnyThread
    private fun updatePitchMatrix() {
      Matrix.setRotateM(
        touchPitchMatrix,
        0,
        -touchPitch,
        Math.cos(deviceRoll.toDouble()).toFloat(),
        Math.sin(deviceRoll.toDouble()).toFloat(),
        0f,
      )
    }

    @UiThread
    @Synchronized
    override fun onScrollChange(scrollOffsetDegrees: PointF) {
      touchPitch = scrollOffsetDegrees.y
      updatePitchMatrix()
      Matrix.setRotateM(touchYawMatrix, 0, -scrollOffsetDegrees.x, 0f, 1f, 0f)
    }

    @UiThread
    override fun onSingleTapUp(event: MotionEvent): Boolean {
      return performClick()
    }

    private fun calculateFieldOfViewInYDirection(aspect: Float): Float {
      val landscapeMode = aspect > 1
      return if (landscapeMode) {
        val halfFovX = FIELD_OF_VIEW_DEGREES / 2f
        val tanY = Math.tan(Math.toRadians(halfFovX.toDouble())) / aspect
        val halfFovY = Math.toDegrees(Math.atan(tanY))
        (halfFovY * 2).toFloat()
      } else {
        FIELD_OF_VIEW_DEGREES.toFloat()
      }
    }
  }

  companion object {
    private fun releaseSurface(
      oldSurfaceTexture: SurfaceTexture?,
      oldSurface: Surface?,
    ) {
      oldSurfaceTexture?.release()
      oldSurface?.release()
    }

    private const val FIELD_OF_VIEW_DEGREES = 90
    private const val Z_NEAR = 0.1f
    private const val Z_FAR = 100f
    private const val PX_PER_DEGREES = 25f

    const val UPRIGHT_ROLL = Math.PI.toFloat()
  }
}
