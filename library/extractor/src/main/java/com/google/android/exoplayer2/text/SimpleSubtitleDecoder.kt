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
package com.google.android.exoplayer2.text

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.decoder.SimpleDecoder
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import java.nio.ByteBuffer

/** Base class for subtitle parsers that use their own decode thread. */
abstract class SimpleSubtitleDecoder protected constructor(
    private val name: String
) : SimpleDecoder<SubtitleInputBuffer, SubtitleOutputBuffer, SubtitleDecoderException>(
    Array(2) { SubtitleInputBuffer() },
    Array(2) { SubtitleOutputBufferPlaceholder() }
), SubtitleDecoder {

  init {
    setInitialInputBufferSize(1024)
  }

  override fun getName(): String {
    return name
  }

  override fun setPositionUs(positionUs: Long) {
    // Do nothing
  }

  override fun createInputBuffer(): SubtitleInputBuffer {
    return SubtitleInputBuffer()
  }

  override fun createOutputBuffer(): SubtitleOutputBuffer {
    return object : SubtitleOutputBuffer() {
      override fun release() {
        this@SimpleSubtitleDecoder.releaseOutputBuffer(this)
      }
    }
  }

  override fun createUnexpectedDecodeException(error: Throwable): SubtitleDecoderException {
    return SubtitleDecoderException("Unexpected decode error", error)
  }

  override fun decode(
      inputBuffer: SubtitleInputBuffer,
      outputBuffer: SubtitleOutputBuffer,
      reset: Boolean
  ): SubtitleDecoderException? {
    return try {
      val inputData: ByteBuffer = checkNotNull(inputBuffer.data)!!
      val subtitle = decode(inputData.array(), inputData.limit(), reset)
      outputBuffer.setContent(inputBuffer.timeUs, subtitle, inputBuffer.subsampleOffsetUs)
      outputBuffer.clearFlag(C.BUFFER_FLAG_DECODE_ONLY)
      null
    } catch (e: SubtitleDecoderException) {
      e
    }
  }

  /**
   * Decodes data into a [Subtitle].
   *
   * @param data An array holding the data to be decoded, starting at position 0.
   * @param length The number of bytes from `data` to be decoded.
   * @param reset Whether the decoder must be reset before decoding.
   * @return The decoded [Subtitle].
   * @throws SubtitleDecoderException If a decoding error occurs.
   */
  @Throws(SubtitleDecoderException::class)
  protected abstract fun decode(data: ByteArray, length: Int, reset: Boolean): Subtitle

  private class SubtitleOutputBufferPlaceholder : SubtitleOutputBuffer() {
    override fun release() {}
  }
}
