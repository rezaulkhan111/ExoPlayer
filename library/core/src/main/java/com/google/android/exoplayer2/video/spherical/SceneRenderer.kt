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

import android.graphics.SurfaceTexture
import android.media.MediaFormat
import android.opengl.GLES20
import android.opengl.Matrix
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.GlUtil
import com.google.android.exoplayer2.util.GlUtil.checkGlError
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.TimedValueQueue
import com.google.android.exoplayer2.video.VideoFrameMetadataListener
import java.util.concurrent.atomic.AtomicBoolean

/** Renders a GL Scene. */
internal class SceneRenderer : VideoFrameMetadataListener, CameraMotionListener {

  private val frameAvailable: AtomicBoolean = AtomicBoolean()
  private val resetRotationAtNextFrame: AtomicBoolean = AtomicBoolean(true)
  private val projectionRenderer: ProjectionRenderer = ProjectionRenderer()
  private val frameRotationQueue: FrameRotationQueue = FrameRotationQueue()
  private val sampleTimestampQueue: TimedValueQueue<Long> = TimedValueQueue()
  private val projectionQueue: TimedValueQueue<Projection> = TimedValueQueue()
  private val rotationMatrix: FloatArray = FloatArray(16)
  private val tempMatrix: FloatArray = FloatArray(16)

  // Used by GL thread only
  private var textureId: Int = 0
  private var surfaceTexture: SurfaceTexture? = null

  // Used by other threads only
  @Volatile
  private var defaultStereoMode: Int = C.STEREO_MODE_MONO
  private var lastStereoMode: Int = Format.NO_VALUE
  private var lastProjectionData: ByteArray? = null

  /**
   * Sets the default stereo mode. If the played video doesn't contain a stereo mode the default one
   * is used.
   *
   * @param stereoMode A [C.StereoMode] value.
   */
  fun setDefaultStereoMode(stereoMode: Int) {
    defaultStereoMode = stereoMode
  }

  // Methods called on GL thread.

  /** Initializes the renderer. */
  fun init(): SurfaceTexture {
    try {
      // Set the background frame color. This is only visible if the display mesh isn't a full
      // sphere.
      GLES20.glClearColor(0.5f, 0.5f, 0.5f, 1.0f)
      checkGlError()

      projectionRenderer.init()
      checkGlError()

      textureId = GlUtil.createExternalTexture()
    } catch (e: GlUtil.GlException) {
      Log.e(TAG, "Failed to initialize the renderer", e)
    }
    val surfaceTexture = SurfaceTexture(textureId)
    this.surfaceTexture = surfaceTexture
    surfaceTexture.setOnFrameAvailableListener { frameAvailable.set(true) }
    return surfaceTexture
  }

  /**
   * Draws the scene with a given eye pose and type.
   *
   * @param viewProjectionMatrix 16 element GL matrix.
   * @param rightEye Whether the right eye view should be drawn. If `false`, the left eye view
   *     is drawn.
   */
  fun drawFrame(viewProjectionMatrix: FloatArray, rightEye: Boolean) {
    // glClear isn't strictly necessary when rendering fully spherical panoramas, but it can improve
    // performance on tiled renderers by causing the GPU to discard previous data.
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    try {
      checkGlError()
    } catch (e: GlUtil.GlException) {
      Log.e(TAG, "Failed to draw a frame", e)
    }

    if (frameAvailable.compareAndSet(true, false)) {
      Assertions.checkNotNull(surfaceTexture)!!.updateTexImage()
      try {
        checkGlError()
      } catch (e: GlUtil.GlException) {
        Log.e(TAG, "Failed to draw a frame", e)
      }
      if (resetRotationAtNextFrame.compareAndSet(true, false)) {
        GlUtil.setToIdentity(rotationMatrix)
      }
      val lastFrameTimestampNs = surfaceTexture!!.timestamp
      val sampleTimestampUs = sampleTimestampQueue.poll(lastFrameTimestampNs)
      if (sampleTimestampUs != null) {
        frameRotationQueue.pollRotationMatrix(rotationMatrix, sampleTimestampUs)
      }
      val projection = projectionQueue.pollFloor(lastFrameTimestampNs)
      if (projection != null) {
        projectionRenderer.setProjection(projection)
      }
    }
    Matrix.multiplyMM(tempMatrix, 0, viewProjectionMatrix, 0, rotationMatrix, 0)
    projectionRenderer.draw(textureId, tempMatrix, rightEye)
  }

  /** Cleans up GL resources. */
  fun shutdown() {
    projectionRenderer.shutdown()
  }

  // Methods called on playback thread.

  // VideoFrameMetadataListener implementation.

  override fun onVideoFrameAboutToBeRendered(
    presentationTimeUs: Long,
    releaseTimeNs: Long,
    format: Format?,
    mediaFormat: MediaFormat?,
  ) {
    sampleTimestampQueue.add(releaseTimeNs, presentationTimeUs)
    if (format != null) {
      setProjection(format.projectionData, format.stereoMode, releaseTimeNs)
    }
  }

  // CameraMotionListener implementation.

  override fun onCameraMotion(timeUs: Long, rotation: FloatArray?) {
    if (rotation != null) {
      frameRotationQueue.setRotation(timeUs, rotation)
    }
  }

  override fun onCameraMotionReset() {
    sampleTimestampQueue.clear()
    frameRotationQueue.reset()
    resetRotationAtNextFrame.set(true)
  }

  /**
   * Sets projection data and stereo mode of the media to be played.
   *
   * @param projectionData Contains the projection data to be rendered.
   * @param stereoMode A [C.StereoMode] value.
   * @param timeNs When then new projection should be used.
   */
  private fun setProjection(
    projectionData: ByteArray?,
    stereoMode: Int,
    timeNs: Long,
  ) {
    val oldProjectionData = lastProjectionData
    val oldStereoMode = lastStereoMode
    lastProjectionData = projectionData
    lastStereoMode = if (stereoMode == Format.NO_VALUE) defaultStereoMode else stereoMode
    if (oldStereoMode == lastStereoMode && (oldProjectionData contentEquals lastProjectionData)) {
      return
    }

    var projectionFromData: Projection? = null
    if (lastProjectionData != null) {
      projectionFromData = ProjectionDecoder.decode(lastProjectionData!!, lastStereoMode)
    }
    val projection =
      if (projectionFromData != null && ProjectionRenderer.isSupported(projectionFromData)) {
        projectionFromData
      } else {
        Projection.createEquirectangular(lastStereoMode)
      }
    projectionQueue.add(timeNs, projection)
  }

  private companion object {
    private const val TAG = "SceneRenderer"
  }
}
