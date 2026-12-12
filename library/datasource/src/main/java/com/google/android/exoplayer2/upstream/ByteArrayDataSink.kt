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
import com.google.android.exoplayer2.util.Util.castNonNull
import java.io.ByteArrayOutputStream
import java.io.IOException

/** A [DataSink] for writing to a byte array. */
class ByteArrayDataSink : DataSink {

  private var stream: ByteArrayOutputStream? = null

  @Throws(IOException::class)
  override fun open(dataSpec: DataSpec?) {
    val spec = checkNotNull(dataSpec)
    if (spec.length == C.LENGTH_UNSET.toLong()) {
      stream = ByteArrayOutputStream()
    } else {
      Assertions.checkArgument(spec.length <= Int.MAX_VALUE)
      stream = ByteArrayOutputStream(spec.length.toInt())
    }
  }

  @Throws(IOException::class)
  override fun close() {
    castNonNull(stream)!!.close()
  }

  @Throws(IOException::class)
  override fun write(buffer: ByteArray?, offset: Int, length: Int) {
    castNonNull(stream)!!.write(buffer!!, offset, length)
  }

  /**
   * Returns the data written to the sink since the last call to [open], or null if
   * [open] has never been called.
   */
  fun getData(): ByteArray? {
    return stream?.toByteArray()
  }
}
