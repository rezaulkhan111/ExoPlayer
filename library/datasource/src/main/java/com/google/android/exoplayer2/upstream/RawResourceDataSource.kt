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
import android.content.res.Resources
import android.net.Uri
import android.text.TextUtils
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Util.castNonNull
import java.io.EOFException
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.min

/**
 * A [DataSource] for reading a raw resource inside the APK.
 */
class RawResourceDataSource(context: Context) : BaseDataSource(/* isNetwork= */ false) {

  /** Thrown when an [IOException] is encountered reading from a raw resource. */
  open class RawResourceDataSourceException : DataSourceException {

    /**
     * @deprecated Use [RawResourceDataSourceException].
     */
    @Deprecated("Use RawResourceDataSourceException(String?, Throwable?, Int)")
    constructor(message: String?) : super(message, /* cause= */ null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)

    /**
     * @deprecated Use [RawResourceDataSourceException].
     */
    @Deprecated("Use RawResourceDataSourceException(String?, Throwable?, Int)")
    constructor(cause: Throwable?) : super(cause, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)

    /** Creates a new instance. */
    constructor(
        message: String?,
        cause: Throwable?,
        @PlaybackException.ErrorCode errorCode: Int
    ) : super(message, cause, errorCode)
  }

  private val resources: Resources = context.resources
  private val packageName: String = context.packageName

  private var uri: Uri? = null
  private var assetFileDescriptor: AssetFileDescriptor? = null
  private var inputStream: InputStream? = null
  private var bytesRemaining: Long = 0
  private var opened: Boolean = false

  @Throws(RawResourceDataSourceException::class)
  override fun open(dataSpec: DataSpec?): Long {
    val spec = checkNotNull(dataSpec)
    val dataUri = spec.uri
    this.uri = dataUri

    val resourceId: Int
    if (TextUtils.equals(RAW_RESOURCE_SCHEME, dataUri.scheme) ||
        (TextUtils.equals(ContentResolver.SCHEME_ANDROID_RESOURCE, dataUri.scheme) &&
            dataUri.pathSegments.size == 1 &&
            Assertions.checkNotNull(dataUri.lastPathSegment)!!.matches(Regex("\\d+")))) {
      try {
        resourceId = Assertions.checkNotNull(dataUri.lastPathSegment)!!.toInt()
      } catch (e: NumberFormatException) {
        throw RawResourceDataSourceException(
            "Resource identifier must be an integer.",
            /* cause= */ null,
            PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK)
      }
    } else if (TextUtils.equals(ContentResolver.SCHEME_ANDROID_RESOURCE, dataUri.scheme)) {
      var path = Assertions.checkNotNull(dataUri.path)!!
      if (path.startsWith("/")) {
        path = path.substring(1)
      }
      val host = dataUri.host
      val resourceName = (if (TextUtils.isEmpty(host)) "" else "$host:") + path
      resourceId =
          resources.getIdentifier(
              resourceName, /* defType= */ "raw", /* defPackage= */ packageName)
      if (resourceId == 0) {
        throw RawResourceDataSourceException(
            "Resource not found.",
            /* cause= */ null,
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
      }
    } else {
      throw RawResourceDataSourceException(
          "URI must either use scheme $RAW_RESOURCE_SCHEME or ${ContentResolver.SCHEME_ANDROID_RESOURCE}",
          /* cause= */ null,
          PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK)
    }

    transferInitializing(spec)

    val descriptor: AssetFileDescriptor?
    try {
      descriptor = resources.openRawResourceFd(resourceId)
    } catch (e: Resources.NotFoundException) {
      throw RawResourceDataSourceException(
          /* message= */ null, e, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
    }

    this.assetFileDescriptor = descriptor
    if (descriptor == null) {
      throw RawResourceDataSourceException(
          "Resource is compressed: $dataUri",
          /* cause= */ null,
          PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
    }

    val assetFileDescriptorLength = descriptor.length
    val stream = FileInputStream(descriptor.fileDescriptor)
    this.inputStream = stream

    try {
      if (assetFileDescriptorLength != AssetFileDescriptor.UNKNOWN_LENGTH &&
          spec.position > assetFileDescriptorLength) {
        throw RawResourceDataSourceException(
            /* message= */ null,
            /* cause= */ null,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
      }
      val assetFileDescriptorOffset = descriptor.startOffset
      val skipped =
          stream.skip(assetFileDescriptorOffset + spec.position) - assetFileDescriptorOffset
      if (skipped != spec.position) {
        throw RawResourceDataSourceException(
            /* message= */ null,
            /* cause= */ null,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
      }
      if (assetFileDescriptorLength == AssetFileDescriptor.UNKNOWN_LENGTH) {
        val channel = stream.channel
        if (channel.size() == 0L) {
          bytesRemaining = C.LENGTH_UNSET.toLong()
        } else {
          bytesRemaining = channel.size() - channel.position()
          if (bytesRemaining < 0) {
            throw RawResourceDataSourceException(
                /* message= */ null,
                /* cause= */ null,
                PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
          }
        }
      } else {
        bytesRemaining = assetFileDescriptorLength - skipped
        if (bytesRemaining < 0) {
          throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
      }
    } catch (e: RawResourceDataSourceException) {
      throw e
    } catch (e: IOException) {
      throw RawResourceDataSourceException(
          /* message= */ null, e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
    }

    if (spec.length != C.LENGTH_UNSET.toLong()) {
      bytesRemaining =
          if (bytesRemaining == C.LENGTH_UNSET.toLong())
            spec.length
          else
            min(bytesRemaining, spec.length)
    }
    opened = true
    transferStarted(spec)
    return if (spec.length != C.LENGTH_UNSET.toLong()) spec.length else bytesRemaining
  }

  @Throws(RawResourceDataSourceException::class)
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
      throw RawResourceDataSourceException(
          /* message= */ null, e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
    }

    if (bytesRead == -1) {
      if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
        throw RawResourceDataSourceException(
            "End of stream reached having not read sufficient data.",
            EOFException(),
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
      }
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

  @Throws(RawResourceDataSourceException::class)
  override fun close() {
    uri = null
    try {
      inputStream?.close()
    } catch (e: IOException) {
      throw RawResourceDataSourceException(
          /* message= */ null, e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
    } finally {
      inputStream = null
      try {
        assetFileDescriptor?.close()
      } catch (e: IOException) {
        throw RawResourceDataSourceException(
            /* message= */ null, e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
      } finally {
        assetFileDescriptor = null
        if (opened) {
          opened = false
          transferEnded()
        }
      }
    }
  }

  companion object {
    /** The scheme part of a raw resource URI. */
    const val RAW_RESOURCE_SCHEME = "rawresource"

    /**
     * Builds a [Uri] for the specified raw resource identifier.
     *
     * @param rawResourceId A raw resource identifier.
     * @return The corresponding [Uri].
     */
    @JvmStatic
    fun buildRawResourceUri(rawResourceId: Int): Uri {
      return Uri.parse("$RAW_RESOURCE_SCHEME:///$rawResourceId")
    }
  }
}
