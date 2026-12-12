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
package com.google.android.exoplayer2.upstream

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.util.Assertions
import java.io.IOException
import kotlin.math.min

/** A [DataSource] for reading from a byte array. */
class ByteArrayDataSource(
    private val data: ByteArray
) : BaseDataSource(/* isNetwork= */ false) {

  private var uri: Uri? = null
  private var readPosition: Int = 0
  private var bytesRemaining: Int = 0
  private var opened: Boolean = false

  init {
    Assertions.checkNotNull(data)
    Assertions.checkArgument(data.isNotEmpty())
  }

  @Throws(IOException::class)
  override fun open(dataSpec: DataSpec?): Long {
    val spec = checkNotNull(dataSpec)
    uri = spec.uri
    transferInitializing(spec)
    if (spec.position > data.size) {
      throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
    }
    readPosition = spec.position.toInt()
    bytesRemaining = data.size - spec.position.toInt()
    if (spec.length != C.LENGTH_UNSET.toLong()) {
      bytesRemaining = min(bytesRemaining.toLong(), spec.length).toInt()
    }
    opened = true
    transferStarted(spec)
    return if (spec.length != C.LENGTH_UNSET.toLong()) spec.length else bytesRemaining.toLong()
  }

  override fun read(buffer: ByteArray?, offset: Int, length: Int): Int {
    if (length == 0) {
      return 0
    } else if (bytesRemaining == 0) {
      return C.RESULT_END_OF_INPUT
    }

    val actualLength = min(length, bytesRemaining)
    System.arraycopy(data, readPosition, buffer!!, offset, actualLength)
    readPosition += actualLength
    bytesRemaining -= actualLength
    bytesTransferred(actualLength)
    return actualLength
  }

  override fun getUri(): Uri? {
    return uri
  }

  override fun close() {
    if (opened) {
      opened = false
      transferEnded()
    }
    uri = null
  }
}
