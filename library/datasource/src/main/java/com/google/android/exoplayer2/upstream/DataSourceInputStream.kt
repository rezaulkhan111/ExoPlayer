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

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions
import java.io.IOException
import java.io.InputStream

/**
 * Allows data corresponding to a given [DataSpec] to be read from a [DataSource] and
 * consumed through an [InputStream].
 */
class DataSourceInputStream(
    private val dataSource: DataSource,
    private val dataSpec: DataSpec
) : InputStream() {

  private val singleByteArray: ByteArray = ByteArray(1)

  private var opened = false
  private var closed = false
  private var totalBytesRead: Long = 0

  /** Returns the total number of bytes that have been read or skipped. */
  fun bytesRead(): Long {
    return totalBytesRead
  }

  /**
   * Optional call to open the underlying [DataSource].
   *
   * <p>Calling this method does nothing if the [DataSource] is already open. Calling this
   * method is optional, since the read and skip methods will automatically open the underlying
   * [DataSource] if it's not open already.
   *
   * @throws IOException If an error occurs opening the [DataSource].
   */
  @Throws(IOException::class)
  fun open() {
    checkOpened()
  }

  @Throws(IOException::class)
  override fun read(): Int {
    val length = read(singleByteArray)
    return if (length == -1) -1 else singleByteArray[0].toInt() and 0xFF
  }

  @Throws(IOException::class)
  override fun read(buffer: ByteArray): Int {
    return read(buffer, 0, buffer.size)
  }

  @Throws(IOException::class)
  override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
    Assertions.checkState(!closed)
    checkOpened()
    val bytesRead = dataSource.read(buffer, offset, length)
    return if (bytesRead == C.RESULT_END_OF_INPUT) {
      -1
    } else {
      totalBytesRead += bytesRead.toLong()
      bytesRead
    }
  }

  @Throws(IOException::class)
  override fun close() {
    if (!closed) {
      dataSource.close()
      closed = true
    }
  }

  @Throws(IOException::class)
  private fun checkOpened() {
    if (!opened) {
      dataSource.open(dataSpec)
      opened = true
    }
  }
}
