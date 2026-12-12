/*
 * Copyright (C) 2021 The Android Open Source Project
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
import java.io.IOException
import java.util.Arrays

/** Utility methods for [DataSource]. */
class DataSourceUtil private constructor() {

  companion object {

    /**
     * Reads data from the specified opened [DataSource] until it ends, and returns a byte array
     * containing the read data.
     *
     * @param dataSource The source from which to read.
     * @return The concatenation of all read data.
     * @throws IOException If an error occurs reading from the source.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun readToEnd(dataSource: DataSource): ByteArray {
      var data = ByteArray(1024)
      var position = 0
      var bytesRead = 0
      while (bytesRead != C.RESULT_END_OF_INPUT) {
        if (position == data.size) {
          data = Arrays.copyOf(data, data.size * 2)
        }
        bytesRead = dataSource.read(data, position, data.size - position)
        if (bytesRead != C.RESULT_END_OF_INPUT) {
          position += bytesRead
        }
      }
      return Arrays.copyOf(data, position)
    }

    /**
     * Reads `length` bytes from the specified opened [DataSource], and returns a byte
     * array containing the read data.
     *
     * @param dataSource The source from which to read.
     * @return The read data.
     * @throws IOException If an error occurs reading from the source.
     * @throws IllegalStateException If the end of the source was reached before `length` bytes
     *     could be read.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun readExactly(dataSource: DataSource, length: Int): ByteArray {
      val data = ByteArray(length)
      var position = 0
      while (position < length) {
        val bytesRead = dataSource.read(data, position, data.size - position)
        if (bytesRead == C.RESULT_END_OF_INPUT) {
          throw IllegalStateException(
              "Not enough data could be read: $position < $length")
        }
        position += bytesRead
      }
      return data
    }

    /**
     * Closes a [DataSource], suppressing any [IOException] that may occur.
     *
     * @param dataSource The [DataSource] to close.
     */
    @JvmStatic
    fun closeQuietly(dataSource: DataSource?) {
      try {
        dataSource?.close()
      } catch (e: IOException) {
        // Ignore.
      }
    }
  }
}
