/*
 * Copyright (C) 2019 The Android Open Source Project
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
package com.google.android.exoplayer2.decoder

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.C.VideoOutputMode
import com.google.android.exoplayer2.Format
import java.nio.ByteBuffer

/** Video decoder output buffer containing video frame data. */
open class VideoDecoderOutputBuffer(
    private val owner: Owner<VideoDecoderOutputBuffer>
) : DecoderOutputBuffer() {

  /** Decoder private data. Used from native code. */
  @JvmField var decoderPrivate: Int = 0

  /** Output mode. */
  @JvmField @VideoOutputMode var mode: Int = 0

  /** RGB buffer for RGB mode. */
  @JvmField var data: ByteBuffer? = null

  @JvmField var width: Int = 0
  @JvmField var height: Int = 0

  /** The format of the input from which this output buffer was decoded. */
  @JvmField var format: Format? = null

  /** YUV planes for YUV mode. */
  @JvmField var yuvPlanes: Array<ByteBuffer?>? = null

  @JvmField var yuvStrides: IntArray? = null
  @JvmField var colorspace: Int = 0

  /** Supplemental data related to the output frame. */
  @JvmField var supplementalData: ByteBuffer? = null

  override fun release() {
    owner.releaseOutputBuffer(this)
  }

  /** Initializes the buffer. */
  fun init(
      timeUs: Long,
      @VideoOutputMode mode: Int,
      supplementalData: ByteBuffer?
  ) {
    this.timeUs = timeUs
    this.mode = mode
    if (supplementalData != null && supplementalData.hasRemaining()) {
      addFlag(C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA)
      val size = supplementalData.limit()
      val currentSuppData = this.supplementalData
      if (currentSuppData == null || currentSuppData.capacity() < size) {
        this.supplementalData = ByteBuffer.allocate(size)
      } else {
        currentSuppData.clear()
      }
      this.supplementalData!!.put(supplementalData)
      this.supplementalData!!.flip()
      supplementalData.position(0)
    } else {
      this.supplementalData = null
    }
  }

  /**
   * Resizes the buffer based on the given stride. Called via JNI after decoding completes.
   *
   * @return Whether the buffer was resized successfully.
   */
  fun initForYuvFrame(width: Int, height: Int, yStride: Int, uvStride: Int, colorspace: Int): Boolean {
    this.width = width
    this.height = height
    this.colorspace = colorspace
    val uvHeight = ((height.toLong() + 1) / 2).toInt()
    if (!isSafeToMultiply(yStride, height) || !isSafeToMultiply(uvStride, uvHeight)) {
      return false
    }
    val yLength = yStride * height
    val uvLength = uvStride * uvHeight
    val minimumYuvSize = yLength + uvLength * 2
    if (!isSafeToMultiply(uvLength, 2) || minimumYuvSize < yLength) {
      return false
    }

    var localData = data
    if (localData == null || localData.capacity() < minimumYuvSize) {
      localData = ByteBuffer.allocateDirect(minimumYuvSize)
      data = localData
    } else {
      localData.position(0)
      localData.limit(minimumYuvSize)
    }

    var localYuvPlanes = yuvPlanes
    if (localYuvPlanes == null) {
      localYuvPlanes = arrayOfNulls(3)
      yuvPlanes = localYuvPlanes
    }

    localYuvPlanes[0] = localData.slice()
    localYuvPlanes[0]!!.limit(yLength)
    localData.position(yLength)
    localYuvPlanes[1] = localData.slice()
    localYuvPlanes[1]!!.limit(uvLength)
    localData.position(yLength + uvLength)
    localYuvPlanes[2] = localData.slice()
    localYuvPlanes[2]!!.limit(uvLength)
    if (yuvStrides == null) {
      yuvStrides = IntArray(3)
    }
    yuvStrides!![0] = yStride
    yuvStrides!![1] = uvStride
    yuvStrides!![2] = uvStride
    return true
  }

  /**
   * Configures the buffer for the given frame dimensions when passing actual frame data via [decoderPrivate].
   */
  fun initForPrivateFrame(width: Int, height: Int) {
    this.width = width
    this.height = height
  }

  companion object {
    const val COLORSPACE_UNKNOWN = 0
    const val COLORSPACE_BT601 = 1
    const val COLORSPACE_BT709 = 2
    const val COLORSPACE_BT2020 = 3

    private fun isSafeToMultiply(a: Int, b: Int): Boolean {
      return a >= 0 && b >= 0 && !(b > 0 && a >= Int.MAX_VALUE / b)
    }
  }
}
