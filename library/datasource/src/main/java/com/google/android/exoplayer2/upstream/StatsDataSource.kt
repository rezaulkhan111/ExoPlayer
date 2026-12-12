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
package com.google.android.exoplayer2.upstream

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import java.io.IOException

/**
 * [DataSource] wrapper which keeps track of bytes transferred, redirected uris, and response
 * headers.
 */
class StatsDataSource(dataSource: DataSource) : DataSource {

  private val dataSource: DataSource = checkNotNull(dataSource)!!

  /** Returns the total number of bytes that have been read from the data source. */
  var bytesRead: Long = 0
    private set

  /**
   * Returns the [Uri] associated with the last [open] call. If redirection
   * occurred, this is the redirected uri.
   */
  var lastOpenedUri: Uri = Uri.EMPTY
    private set

  /** Returns the response headers associated with the last [open] call. */
  var lastResponseHeaders: Map<String, List<String>> = emptyMap()
    private set

  /** Resets the number of bytes read as returned from [bytesRead] to zero. */
  fun resetBytesRead() {
    bytesRead = 0
  }

  override fun addTransferListener(transferListener: TransferListener?) {
    checkNotNull(transferListener)
    dataSource.addTransferListener(transferListener)
  }

  @Throws(IOException::class)
  override fun open(dataSpec: DataSpec?): Long {
    val spec = dataSpec!!
    // Reassign defaults in case dataSource.open throws an exception.
    lastOpenedUri = spec.uri
    lastResponseHeaders = emptyMap()
    val availableBytes = dataSource.open(spec)
    lastOpenedUri = checkNotNull(getUri())!!
    lastResponseHeaders = getResponseHeaders()
    return availableBytes
  }

  @Throws(IOException::class)
  override fun read(buffer: ByteArray?, offset: Int, length: Int): Int {
    val readBytes = dataSource.read(buffer, offset, length)
    if (readBytes != C.RESULT_END_OF_INPUT) {
      this.bytesRead += readBytes.toLong()
    }
    return readBytes
  }

  override fun getUri(): Uri? {
    return dataSource.getUri()
  }

  override fun getResponseHeaders(): Map<String, List<String>> {
    return dataSource.getResponseHeaders()
  }

  @Throws(IOException::class)
  override fun close() {
    dataSource.close()
  }
}
