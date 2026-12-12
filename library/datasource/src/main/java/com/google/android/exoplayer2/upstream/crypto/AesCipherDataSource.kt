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

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Util.castNonNull
import java.io.IOException
import javax.crypto.Cipher

/** A [DataSource] that decrypts the data read from an upstream source. */
class AesCipherDataSource(
    private val secretKey: ByteArray,
    private val upstream: DataSource
) : DataSource {

  private var cipher: AesFlushingCipher? = null

  override fun addTransferListener(transferListener: TransferListener?) {
    checkNotNull(transferListener)
    upstream.addTransferListener(transferListener)
  }

  @Throws(IOException::class)
  override fun open(dataSpec: DataSpec?): Long {
    val spec = dataSpec!!
    val dataLength = upstream.open(spec)
    cipher =
        AesFlushingCipher(
            Cipher.DECRYPT_MODE,
            secretKey,
            spec.key,
            spec.uriPositionOffset + spec.position)
    return dataLength
  }

  @Throws(IOException::class)
  override fun read(buffer: ByteArray?, offset: Int, length: Int): Int {
    if (length == 0) {
      return 0
    }
    val read = upstream.read(buffer, offset, length)
    if (read == C.RESULT_END_OF_INPUT) {
      return C.RESULT_END_OF_INPUT
    }
    castNonNull(cipher)!!.updateInPlace(buffer!!, offset, read)
    return read
  }

  override fun getUri(): Uri? {
    return upstream.getUri()
  }

  override fun getResponseHeaders(): Map<String, List<String>> {
    return upstream.getResponseHeaders()
  }

  @Throws(IOException::class)
  override fun close() {
    cipher = null
    upstream.close()
  }
}
