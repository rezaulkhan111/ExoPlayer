/*
 * Copyright (C) 2020 The Android Open Source Project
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
package com.google.android.exoplayer2.metadata

import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import java.nio.ByteBuffer

/**
 * A [MetadataDecoder] base class that validates input buffers and discards any for which [MetadataInputBuffer.isDecodeOnly] is `true`.
 */
abstract class SimpleMetadataDecoder : MetadataDecoder {

  override fun decode(inputBuffer: MetadataInputBuffer): Metadata? {
    val buffer = checkNotNull(inputBuffer.data)!!
    checkArgument(buffer.position() == 0 && buffer.hasArray() && buffer.arrayOffset() == 0)
    return if (inputBuffer.isDecodeOnly()) null else decode(inputBuffer, buffer)
  }

  /**
   * Called by [decode] after input buffer validation has been performed.
   */
  protected abstract fun decode(inputBuffer: MetadataInputBuffer, buffer: ByteBuffer): Metadata?
}
