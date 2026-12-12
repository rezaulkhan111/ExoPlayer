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

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Buffer for [SimpleDecoder] output. */
open class SimpleDecoderOutputBuffer(
    private val owner: Owner<SimpleDecoderOutputBuffer>
) : DecoderOutputBuffer() {

  @JvmField var data: ByteBuffer? = null

  /**
   * Initializes the buffer.
   *
   * @param timeUs The presentation timestamp for the buffer, in microseconds.
   * @param size An upper bound on the size of the data that will be written to the buffer.
   * @return The [data] buffer, for convenience.
   */
  fun init(timeUs: Long, size: Int): ByteBuffer {
    this.timeUs = timeUs
    var buf = data
    if (buf == null || buf.capacity() < size) {
      buf = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
      data = buf
    }
    buf.position(0)
    buf.limit(size)
    return buf
  }

  override fun clear() {
    super.clear()
    data?.clear()
  }

  override fun release() {
    owner.releaseOutputBuffer(this)
  }
}
