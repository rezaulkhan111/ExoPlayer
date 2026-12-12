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

import android.content.Context
import android.content.res.AssetManager
import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Util.castNonNull
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import kotlin.math.min

/** A [DataSource] for reading from a local asset. */
class AssetDataSource(context: Context) : BaseDataSource(/* isNetwork= */ false) {

  /** Thrown when an [IOException] is encountered reading a local asset. */
  class AssetDataSourceException : DataSourceException {

    /**
     * @deprecated Use [AssetDataSourceException].
     */
    @Deprecated("Use AssetDataSourceException(Throwable?, Int)")
    constructor(cause: IOException) : super(cause, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)

    /**
     * Creates a new instance.
     *
     * @param cause The error cause.
     * @param errorCode See [PlaybackException.ErrorCode].
     */
    constructor(
        cause: Throwable?,
        @PlaybackException.ErrorCode errorCode: Int
    ) : super(cause, errorCode)
  }

  private val assetManager: AssetManager = context.assets

  private var uri: Uri? = null
  private var inputStream: InputStream? = null
  private var bytesRemaining: Long = 0
  private var opened: Boolean = false

  @Throws(AssetDataSourceException::class)
  override fun open(dataSpec: DataSpec?): Long {
    val spec = dataSpec!!
    try {
      val dataUri = spec.uri
      uri = dataUri
      var path = Assertions.checkNotNull(dataUri.path)!!
      if (path.startsWith("/android_asset/")) {
        path = path.substring(15)
      } else if (path.startsWith("/")) {
        path = path.substring(1)
      }
      transferInitializing(spec)
      val stream = assetManager.open(path, AssetManager.ACCESS_RANDOM)
      inputStream = stream
      val skipped = stream.skip(spec.position)
      if (skipped < spec.position) {
        // assetManager.open() returns an AssetInputStream, whose skip() implementation only skips
        // fewer bytes than requested if the skip is beyond the end of the asset's data.
        throw AssetDataSourceException(
            /* cause= */ null, PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
      }
      if (spec.length != C.LENGTH_UNSET.toLong()) {
        bytesRemaining = spec.length
      } else {
        bytesRemaining = stream.available().toLong()
        if (bytesRemaining == Int.MAX_VALUE.toLong()) {
          // assetManager.open() returns an AssetInputStream, whose available() implementation
          // returns Integer.MAX_VALUE if the remaining length is greater than (or equal to)
          // Integer.MAX_VALUE. We don't know the true length in this case, so treat as unbounded.
          bytesRemaining = C.LENGTH_UNSET.toLong()
        }
      }
    } catch (e: AssetDataSourceException) {
      throw e
    } catch (e: IOException) {
      throw AssetDataSourceException(
          e,
          if (e is FileNotFoundException)
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
          else
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
    }

    opened = true
    transferStarted(spec)
    return bytesRemaining
  }

  @Throws(AssetDataSourceException::class)
  override fun read(buffer: ByteArray?, offset: Int, length: Int): Int {
    if (length == 0) {
      return 0
    } else if (bytesRemaining == 0L) {
      return C.RESULT_END_OF_INPUT
    }

    val bytesRead: Int
    try {
      val bytesToRead =
          if (bytesRemaining == C.LENGTH_UNSET.toLong())
            length
          else
            min(bytesRemaining, length.toLong()).toInt()
      bytesRead = castNonNull(inputStream)!!.read(buffer!!, offset, bytesToRead)
    } catch (e: IOException) {
      throw AssetDataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
    }

    if (bytesRead == -1) {
      return C.RESULT_END_OF_INPUT
    }
    if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
      bytesRemaining -= bytesRead.toLong()
    }
    bytesTransferred(bytesRead)
    return bytesRead
  }

  override fun getUri(): Uri? {
    return uri
  }

  @Throws(AssetDataSourceException::class)
  override fun close() {
    uri = null
    try {
      inputStream?.close()
    } catch (e: IOException) {
      throw AssetDataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
    } finally {
      inputStream = null
      if (opened) {
        opened = false
        transferEnded()
      }
    }
  }
}
