/*
 * Copyright (C) 2016 The Android Open Source Project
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

import androidx.annotation.IntDef
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ExoPlayerLibraryInfo
import com.google.android.exoplayer2.Format
import java.nio.ByteBuffer

/**
 * Holds input for a decoder.
 */
open class DecoderInputBuffer @JvmOverloads constructor(
    @BufferReplacementMode var bufferReplacementMode: Int,
    private val paddingSize: Int = 0
) : Buffer() {

  /**
   * Thrown when an attempt is made to write into a [DecoderInputBuffer] whose [bufferReplacementMode] is [BUFFER_REPLACEMENT_MODE_DISABLED] and who [data] capacity is smaller than required.
   */
  class InsufficientCapacityException(
      /** The current capacity of the buffer. */
      @JvmField val currentCapacity: Int,
      /** The required capacity of the buffer. */
      @JvmField val requiredCapacity: Int
  ) : IllegalStateException("Buffer too small ($currentCapacity < $requiredCapacity)")

  @MustBeDocumented
  @Retention(AnnotationRetention.SOURCE)
  @Target(
      AnnotationTarget.FIELD,
      AnnotationTarget.FUNCTION,
      AnnotationTarget.PROPERTY_GETTER,
      AnnotationTarget.PROPERTY_SETTER,
      AnnotationTarget.VALUE_PARAMETER,
      AnnotationTarget.LOCAL_VARIABLE,
      AnnotationTarget.TYPE
  )
  @IntDef(
      BUFFER_REPLACEMENT_MODE_DISABLED,
      BUFFER_REPLACEMENT_MODE_NORMAL,
      BUFFER_REPLACEMENT_MODE_DIRECT
  )
  annotation class BufferReplacementMode

  /** The [Format]. */
  @JvmField var format: Format? = null

  /** [CryptoInfo] for encrypted data. */
  @JvmField val cryptoInfo: CryptoInfo = CryptoInfo()

  /** The buffer's data, or `null` if no data has been set. */
  @JvmField var data: ByteBuffer? = null

  /** Whether the last attempt to read a sample into this buffer failed due to not yet having the DRM keys. */
  @JvmField var waitingForKeys: Boolean = false

  /** The time at which the sample should be presented. */
  @JvmField var timeUs: Long = 0

  /** Supplemental data related to the buffer. */
  @JvmField var supplementalData: ByteBuffer? = null

  /**
   * Clears [supplementalData] and ensures that it's large enough to accommodate `length` bytes.
   */
  fun resetSupplementalData(length: Int) {
    val currentData = supplementalData
    if (currentData == null || currentData.capacity() < length) {
      supplementalData = ByteBuffer.allocate(length)
    } else {
      currentData.clear()
    }
  }

  /**
   * Ensures that [data] is large enough to accommodate a write of a given length at its current position.
   */
  fun ensureSpaceForWrite(length: Int) {
    val reqLength = length + paddingSize
    val currentData = data
    if (currentData == null) {
      data = createReplacementByteBuffer(reqLength)
      return
    }
    val capacity = currentData.capacity()
    val position = currentData.position()
    val requiredCapacity = position + reqLength
    if (capacity >= requiredCapacity) {
      data = currentData
      return
    }
    val newData = createReplacementByteBuffer(requiredCapacity)
    newData.order(currentData.order())
    if (position > 0) {
      currentData.flip()
      newData.put(currentData)
    }
    data = newData
  }

  /** Returns whether the [C.BUFFER_FLAG_ENCRYPTED] flag is set. */
  fun isEncrypted(): Boolean {
    return getFlag(C.BUFFER_FLAG_ENCRYPTED)
  }

  /** Flips [data] and [supplementalData] in preparation for being queued to a decoder. */
  fun flip() {
    data?.flip()
    supplementalData?.flip()
  }

  override fun clear() {
    super.clear()
    data?.clear()
    supplementalData?.clear()
    waitingForKeys = false
  }

  private fun createReplacementByteBuffer(requiredCapacity: Int): ByteBuffer {
    return when (bufferReplacementMode) {
      BUFFER_REPLACEMENT_MODE_NORMAL -> ByteBuffer.allocate(requiredCapacity)
      BUFFER_REPLACEMENT_MODE_DIRECT -> ByteBuffer.allocateDirect(requiredCapacity)
      else -> {
        val currentCapacity = data?.capacity() ?: 0
        throw InsufficientCapacityException(currentCapacity, requiredCapacity)
      }
    }
  }

  companion object {

    init {
      ExoPlayerLibraryInfo.registerModule("goog.exo.decoder")
    }

    /** Disallows buffer replacement. */
    const val BUFFER_REPLACEMENT_MODE_DISABLED = 0

    /** Allows buffer replacement using [ByteBuffer.allocate]. */
    const val BUFFER_REPLACEMENT_MODE_NORMAL = 1

    /** Allows buffer replacement using [ByteBuffer.allocateDirect]. */
    const val BUFFER_REPLACEMENT_MODE_DIRECT = 2

    /** Returns a new instance that's not able to hold any data. */
    @JvmStatic
    fun newNoDataInstance(): DecoderInputBuffer {
      return DecoderInputBuffer(BUFFER_REPLACEMENT_MODE_DISABLED)
    }
  }
}
