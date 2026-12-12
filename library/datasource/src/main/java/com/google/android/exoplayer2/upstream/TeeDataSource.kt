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
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import java.io.IOException

/** Tees data into a [DataSink] as the data is read. */
class TeeDataSource(
    upstream: DataSource,
    dataSink: DataSink
) : DataSource {

  private val upstream: DataSource = checkNotNull(upstream)!!
  private val dataSink: DataSink = checkNotNull(dataSink)!!

  private var dataSinkNeedsClosing = false
  private var bytesRemaining: Long = 0

  override fun addTransferListener(transferListener: TransferListener?) {
    checkNotNull(transferListener)
    upstream.addTransferListener(transferListener)
  }

  @Throws(IOException::class)
  override fun open(dataSpec: DataSpec?): Long {
    val spec = dataSpec!!
    bytesRemaining = upstream.open(spec)
    if (bytesRemaining == 0L) {
      return 0
    }
    var targetSpec = spec
    if (spec.length == C.LENGTH_UNSET.toLong() && bytesRemaining != C.LENGTH_UNSET.toLong()) {
      targetSpec = spec.subrange(0, bytesRemaining)
    }
    dataSinkNeedsClosing = true
    dataSink.open(targetSpec)
    return bytesRemaining
  }

  @Throws(IOException::class)
  override fun read(buffer: ByteArray?, offset: Int, length: Int): Int {
    if (bytesRemaining == 0L) {
      return C.RESULT_END_OF_INPUT
    }
    val bytesRead = upstream.read(buffer, offset, length)
    if (bytesRead > 0) {
      dataSink.write(buffer, offset, bytesRead)
      if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
        bytesRemaining -= bytesRead.toLong()
      }
    }
    return bytesRead
  }

  override fun getUri(): Uri? {
    return upstream.getUri()
  }

  override fun getResponseHeaders(): Map<String, List<String>> {
    return upstream.getResponseHeaders()
  }

  @Throws(IOException::class)
  override fun close() {
    try {
      upstream.close()
    } finally {
      if (dataSinkNeedsClosing) {
        dataSinkNeedsClosing = false
        dataSink.close()
      }
    }
  }
}
