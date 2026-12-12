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
package com.google.android.exoplayer2.upstream.crypto

import com.google.android.exoplayer2.upstream.DataSink
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.util.Util.castNonNull
import java.io.IOException
import javax.crypto.Cipher
import kotlin.math.min

/** A wrapping [DataSink] that encrypts the data being consumed. */
class AesCipherDataSink @JvmOverloads constructor(
    private val secretKey: ByteArray,
    private val wrappedDataSink: DataSink,
    private val scratch: ByteArray? = null
) : DataSink {

  private var cipher: AesFlushingCipher? = null

  @Throws(IOException::class)
  override fun open(dataSpec: DataSpec?) {
    val spec = checkNotNull(dataSpec)
    wrappedDataSink.open(spec)
    cipher =
        AesFlushingCipher(
            Cipher.ENCRYPT_MODE,
            secretKey,
            spec.key,
            spec.uriPositionOffset + spec.position)
  }

  @Throws(IOException::class)
  override fun write(buffer: ByteArray?, offset: Int, length: Int) {
    val buf = checkNotNull(buffer)
    val cipher = castNonNull(this.cipher)!!
    val scratchBuf = scratch
    if (scratchBuf == null) {
      // In-place mode. Writes over the input data.
      cipher.updateInPlace(buf, offset, length)
      wrappedDataSink.write(buf, offset, length)
    } else {
      // Use scratch space. The original data remains intact.
      var bytesProcessed = 0
      while (bytesProcessed < length) {
        val bytesToProcess = min(length - bytesProcessed, scratchBuf.size)
        cipher.update(buf, offset + bytesProcessed, bytesToProcess, scratchBuf, /* outOffset= */ 0)
        wrappedDataSink.write(scratchBuf, /* offset= */ 0, bytesToProcess)
        bytesProcessed += bytesToProcess
      }
    }
  }

  @Throws(IOException::class)
  override fun close() {
    cipher = null
    wrappedDataSink.close()
  }
}
