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

import com.google.android.exoplayer2.BaseRenderer
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ExoPlaybackException
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.Renderer
import com.google.android.exoplayer2.RendererCapabilities
import com.google.android.exoplayer2.decoder.DecoderInputBuffer
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.ParsableByteArray
import com.google.android.exoplayer2.util.Util.castNonNull
import java.nio.ByteBuffer

/** A [Renderer] that parses the camera motion track. */
class CameraMotionRenderer : BaseRenderer(C.TRACK_TYPE_CAMERA_MOTION) {

  private val buffer: DecoderInputBuffer =
    DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
  private val scratch: ParsableByteArray = ParsableByteArray()

  private var offsetUs: Long = 0
  private var listener: CameraMotionListener? = null
  private var lastTimestampUs: Long = 0

  override fun getName(): String {
    return TAG
  }

  override fun supportsFormat(format: Format?): Int {
    return if (MimeTypes.APPLICATION_CAMERA_MOTION == format?.sampleMimeType) {
      RendererCapabilities.create(C.FORMAT_HANDLED)
    } else {
      RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
    }
  }

  @Throws(ExoPlaybackException::class)
  override fun handleMessage(messageType: Int, message: Any?) {
    if (messageType == Renderer.MSG_SET_CAMERA_MOTION_LISTENER) {
      listener = message as CameraMotionListener?
    } else {
      super.handleMessage(messageType, message)
    }
  }

  @Throws(ExoPlaybackException::class)
  override fun onStreamChanged(formats: Array<Format>, startPositionUs: Long, offsetUs: Long) {
    this.offsetUs = offsetUs
  }

  @Throws(ExoPlaybackException::class)
  override fun onPositionReset(positionUs: Long, joining: Boolean) {
    lastTimestampUs = Long.MIN_VALUE
    resetListener()
  }

  override fun onDisabled() {
    resetListener()
  }

  @Throws(ExoPlaybackException::class)
  override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
    // Keep reading available samples as long as the sample time is not too far into the future.
    while (!hasReadStreamToEnd() && (lastTimestampUs < positionUs + SAMPLE_WINDOW_DURATION_US)) {
      buffer.clear()
      val formatHolder = getFormatHolder()
      val result = readSource(formatHolder, buffer, /* readFlags= */ 0)
      if (result != C.RESULT_BUFFER_READ || buffer.isEndOfStream) {
        return
      }

      lastTimestampUs = buffer.timeUs
      if (listener == null || buffer.isDecodeOnly) {
        continue
      }

      buffer.flip()
      val rotation = parseMetadata(castNonNull(buffer.data)!!) ?: continue

      castNonNull(listener)!!.onCameraMotion(lastTimestampUs - offsetUs, rotation)
    }
  }

  override fun isEnded(): Boolean {
    return hasReadStreamToEnd()
  }

  override fun isReady(): Boolean {
    return true
  }

  private fun parseMetadata(data: ByteBuffer): FloatArray? {
    if (data.remaining() != 16) {
      return null
    }
    scratch.reset(data.array(), data.limit())
    scratch.setPosition(data.arrayOffset() + 4) // skip reserved bytes too.
    val result = FloatArray(3)
    for (i in 0..2) {
      result[i] = Float.fromBits(scratch.readLittleEndianInt())
    }
    return result
  }

  private fun resetListener() {
    listener?.onCameraMotionReset()
  }

  private companion object {
    private const val TAG = "CameraMotionRenderer"
    // The amount of time to read samples ahead of the current time.
    private const val SAMPLE_WINDOW_DURATION_US = 100_000
  }
}
