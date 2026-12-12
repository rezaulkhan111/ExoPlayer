/*
 * Copyright (C) 2017 The Android Open Source Project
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
import android.util.Base64
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ParserException
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Util
import com.google.android.exoplayer2.util.Util.castNonNull
import com.google.common.base.Charsets
import java.io.IOException
import java.net.URLDecoder
import kotlin.math.min

/** A [DataSource] for reading data URLs, as defined by RFC 2397. */
class DataSchemeDataSource : BaseDataSource(/* isNetwork= */ false) {

  private var dataSpec: DataSpec? = null
  private var data: ByteArray? = null
  private var readPosition: Int = 0
  private var bytesRemaining: Int = 0

  @Throws(IOException::class)
  override fun open(dataSpec: DataSpec?): Long {
    val spec = checkNotNull(dataSpec)
    transferInitializing(spec)
    this.dataSpec = spec
    val uri = spec.uri
    val scheme = uri.scheme
    Assertions.checkArgument(SCHEME_DATA == scheme, "Unsupported scheme: $scheme")
    val uriParts = Util.split(uri.schemeSpecificPart, ",")
    if (uriParts.size != 2) {
      throw ParserException.createForMalformedDataOfUnknownType(
          "Unexpected URI format: $uri", /* cause= */ null)
    }
    val dataString = uriParts[1]
    if (uriParts[0]!!.contains(";base64")) {
      try {
        data = Base64.decode(dataString, Base64.DEFAULT)
      } catch (e: IllegalArgumentException) {
        throw ParserException.createForMalformedDataOfUnknownType(
            "Error while parsing Base64 encoded string: $dataString", e)
      }
    } else {
      // TODO: Add support for other charsets.
      data = Util.getUtf8Bytes(URLDecoder.decode(dataString, Charsets.US_ASCII.name()))
    }
    val localData = data!!
    if (spec.position > localData.size) {
      data = null
      throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
    }
    readPosition = spec.position.toInt()
    bytesRemaining = localData.size - readPosition
    if (spec.length != C.LENGTH_UNSET.toLong()) {
      bytesRemaining = min(bytesRemaining.toLong(), spec.length).toInt()
    }
    transferStarted(spec)
    return if (spec.length != C.LENGTH_UNSET.toLong()) spec.length else bytesRemaining.toLong()
  }

  override fun read(buffer: ByteArray?, offset: Int, length: Int): Int {
    if (length == 0) {
      return 0
    }
    if (bytesRemaining == 0) {
      return C.RESULT_END_OF_INPUT
    }
    val actualLength = min(length, bytesRemaining)
    System.arraycopy(castNonNull(data)!!, readPosition, buffer!!, offset, actualLength)
    readPosition += actualLength
    bytesRemaining -= actualLength
    bytesTransferred(actualLength)
    return actualLength
  }

  override fun getUri(): Uri? {
    return dataSpec?.uri
  }

  override fun close() {
    if (data != null) {
      data = null
      transferEnded()
    }
    dataSpec = null
  }

  companion object {
    const val SCHEME_DATA = "data"
  }
}
