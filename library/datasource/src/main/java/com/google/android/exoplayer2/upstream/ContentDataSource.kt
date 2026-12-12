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

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.util.Util.castNonNull
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException

/** A [DataSource] for reading from a content URI. */
class ContentDataSource(context: Context) : BaseDataSource(/* isNetwork= */ false) {

  /** Thrown when an [IOException] is encountered reading from a content URI. */
  open class ContentDataSourceException : DataSourceException {

    /**
     * @deprecated Use [ContentDataSourceException].
     */
    @Deprecated("Use ContentDataSourceException(IOException?, Int)")
    constructor(cause: IOException) : super(cause, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)

    /** Creates a new instance. */
    constructor(
        cause: IOException?,
        @PlaybackException.ErrorCode errorCode: Int
    ) : super(cause, errorCode)
  }

  private val resolver: ContentResolver = context.contentResolver

  private var uri: Uri? = null
  private var assetFileDescriptor: AssetFileDescriptor? = null
  private var inputStream: FileInputStream? = null
  private var bytesRemaining: Long = 0
  private var opened: Boolean = false

  @Throws(ContentDataSourceException::class)
  @Suppress("InlinedApi")
  override fun open(dataSpec: DataSpec?): Long {
    val spec = checkNotNull(dataSpec)
    try {
      val dataUri = spec.uri
      this.uri = dataUri

      transferInitializing(spec)

      val descriptor: AssetFileDescriptor?
      if ("content" == spec.uri.scheme) {
        val providerOptions = Bundle()
        providerOptions.putBoolean(MediaStore.EXTRA_ACCEPT_ORIGINAL_MEDIA_FORMAT, true)
        descriptor =
            resolver.openTypedAssetFileDescriptor(dataUri, /* mimeType= */ "*/*", providerOptions)
      } else {
        descriptor = resolver.openAssetFileDescriptor(dataUri, "r")
      }
      this.assetFileDescriptor = descriptor
      if (descriptor == null) {
        throw ContentDataSourceException(
            IOException("Could not open file descriptor for: $dataUri"),
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
      }

      val assetFileDescriptorLength = descriptor.length
      val stream = FileInputStream(descriptor.fileDescriptor)
      this.inputStream = stream

      if (assetFileDescriptorLength != AssetFileDescriptor.UNKNOWN_LENGTH &&
          spec.position > assetFileDescriptorLength) {
        throw ContentDataSourceException(
            /* cause= */ null, PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
      }
      val assetFileDescriptorOffset = descriptor.startOffset
      val skipped =
          stream.skip(assetFileDescriptorOffset + spec.position) - assetFileDescriptorOffset
      if (skipped != spec.position) {
        throw ContentDataSourceException(
            /* cause= */ null, PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
      }
      if (assetFileDescriptorLength == AssetFileDescriptor.UNKNOWN_LENGTH) {
        val channel = stream.channel
        val channelSize = channel.size()
        if (channelSize == 0L) {
          bytesRemaining = C.LENGTH_UNSET.toLong()
        } else {
          bytesRemaining = channelSize - channel.position()
          if (bytesRemaining < 0) {
            throw ContentDataSourceException(
                /* cause= */ null, PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
          }
        }
      } else {
        bytesRemaining = assetFileDescriptorLength - skipped
        if (bytesRemaining < 0) {
          throw ContentDataSourceException(
              /* cause= */ null, PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
      }
    } catch (e: ContentDataSourceException) {
      throw e
    } catch (e: IOException) {
      throw ContentDataSourceException(
          e,
          if (e is FileNotFoundException)
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
          else
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
    }

    if (spec.length != C.LENGTH_UNSET.toLong()) {
      bytesRemaining =
          if (bytesRemaining == C.LENGTH_UNSET.toLong())
            spec.length
          else
            Math.min(bytesRemaining, spec.length)
    }
    opened = true
    transferStarted(spec)
    return if (spec.length != C.LENGTH_UNSET.toLong()) spec.length else bytesRemaining
  }

  @Throws(ContentDataSourceException::class)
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
            Math.min(bytesRemaining, length.toLong()).toInt()
      bytesRead = castNonNull(inputStream)!!.read(buffer!!, offset, bytesToRead)
    } catch (e: IOException) {
      throw ContentDataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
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

  @Throws(ContentDataSourceException::class)
  override fun close() {
    uri = null
    try {
      inputStream?.close()
    } catch (e: IOException) {
      throw ContentDataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
    } finally {
      inputStream = null
      try {
        assetFileDescriptor?.close()
      } catch (e: IOException) {
        throw ContentDataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
      } finally {
        assetFileDescriptor = null
        if (opened) {
          opened = false
          transferEnded()
        }
      }
    }
  }
}
