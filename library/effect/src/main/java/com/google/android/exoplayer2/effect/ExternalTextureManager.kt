/*
 * Copyright 2022 The Android Open Source Project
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
package com.google.android.exoplayer2.effect

import android.graphics.SurfaceTexture
import androidx.annotation.WorkerThread
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.FrameInfo
import com.google.android.exoplayer2.util.FrameProcessingException
import com.google.android.exoplayer2.util.GlUtil
import java.util.Queue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Forwards externally produced frames that become available via a [SurfaceTexture] to an
 * [ExternalTextureProcessor] for consumption.
 */
internal class ExternalTextureManager @Throws(FrameProcessingException::class) constructor(
    private val externalTextureProcessor: ExternalTextureProcessor,
    private val frameProcessingTaskExecutor: FrameProcessingTaskExecutor
) : GlTextureProcessor.InputListener {

  private val externalTexId: Int = try {
    GlUtil.createExternalTexture()
  } catch (e: GlUtil.GlException) {
    throw FrameProcessingException(e)
  }

  private val surfaceTexture: SurfaceTexture = SurfaceTexture(externalTexId)
  private val textureTransformMatrix: FloatArray = FloatArray(16)
  private val pendingFrames: Queue<FrameInfo> = ConcurrentLinkedQueue()

  private val availableFrameCount: AtomicInteger = AtomicInteger()
  private val externalTextureProcessorInputCapacity: AtomicInteger = AtomicInteger()

  @Volatile
  private var inputStreamEnded: Boolean = false

  @Volatile
  private var currentFrame: FrameInfo? = null

  private var previousStreamOffsetUs: Long = C.TIME_UNSET

  fun getSurfaceTexture(): SurfaceTexture {
    surfaceTexture.setOnFrameAvailableListener {
      availableFrameCount.getAndIncrement()
      frameProcessingTaskExecutor.submit { maybeQueueFrameToExternalTextureProcessor() }
    }
    return surfaceTexture
  }

  override fun onReadyToAcceptInputFrame() {
    externalTextureProcessorInputCapacity.getAndIncrement()
    frameProcessingTaskExecutor.submit { maybeQueueFrameToExternalTextureProcessor() }
  }

  override fun onInputFrameProcessed(inputTexture: TextureInfo?) {
    currentFrame = null
    frameProcessingTaskExecutor.submit { maybeQueueFrameToExternalTextureProcessor() }
  }

  /**
   * Notifies the [ExternalTextureManager] that a frame with the given [FrameInfo] will
   * become available via the [SurfaceTexture] eventually.
   */
  fun registerInputFrame(frame: FrameInfo) {
    pendingFrames.add(frame)
  }

  /**
   * Returns the number of registered frames that have not been rendered to the external texture yet.
   */
  fun getPendingFrameCount(): Int {
    return pendingFrames.size
  }

  /**
   * Signals the end of the input.
   */
  @WorkerThread
  fun signalEndOfInput() {
    inputStreamEnded = true
    if (pendingFrames.isEmpty() && currentFrame == null) {
      externalTextureProcessor.signalEndOfCurrentInputStream()
    }
  }

  fun release() {
    surfaceTexture.release()
  }

  @WorkerThread
  private fun maybeQueueFrameToExternalTextureProcessor() {
    if (externalTextureProcessorInputCapacity.get() == 0 ||
        availableFrameCount.get() == 0 ||
        currentFrame != null) {
      return
    }

    availableFrameCount.getAndDecrement()
    surfaceTexture.updateTexImage()
    val frame = pendingFrames.remove()
    this.currentFrame = frame

    val currentFrame = checkNotNull(this.currentFrame)!!
    externalTextureProcessorInputCapacity.getAndDecrement()
    surfaceTexture.getTransformMatrix(textureTransformMatrix)
    externalTextureProcessor.setTextureTransformMatrix(textureTransformMatrix)
    val frameTimeNs = surfaceTexture.timestamp
    val streamOffsetUs = currentFrame.streamOffsetUs
    if (streamOffsetUs != previousStreamOffsetUs) {
      if (previousStreamOffsetUs != C.TIME_UNSET) {
        externalTextureProcessor.signalEndOfCurrentInputStream()
      }
      previousStreamOffsetUs = streamOffsetUs
    }
    val presentationTimeUs = (frameTimeNs / 1000) - streamOffsetUs
    externalTextureProcessor.queueInputFrame(
        TextureInfo(
            externalTexId, /* fboId= */ C.INDEX_UNSET, currentFrame.width, currentFrame.height),
        presentationTimeUs)

    if (inputStreamEnded && pendingFrames.isEmpty()) {
      externalTextureProcessor.signalEndOfCurrentInputStream()
    }
  }
}
