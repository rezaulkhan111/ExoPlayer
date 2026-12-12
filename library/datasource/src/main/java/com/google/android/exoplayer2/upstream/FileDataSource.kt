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
import android.system.ErrnoException
import android.system.OsConstants
import android.text.TextUtils
import androidx.annotation.DoNotInline
import androidx.annotation.RequiresApi
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Util.castNonNull
import com.google.errorprone.annotations.CanIgnoreReturnValue
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.math.min

/** A [DataSource] for reading local files. */
class FileDataSource : BaseDataSource(/* isNetwork= */ false) {

  /** Thrown when a [FileDataSource] encounters an error reading a file. */
  open class FileDataSourceException : DataSourceException {

    /**
     * @deprecated Use [FileDataSourceException].
     */
    @Deprecated("Use FileDataSourceException(Throwable?, Int)")
    constructor(cause: Exception) : super(cause, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)

    /**
     * @deprecated Use [FileDataSourceException].
     */
    @Deprecated("Use FileDataSourceException(String?, Throwable?, Int)")
    constructor(message: String?, cause: IOException) : super(message, cause, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)

    /** Creates a [FileDataSourceException]. */
    constructor(
        cause: Throwable?,
        @PlaybackException.ErrorCode errorCode: Int
    ) : super(cause, errorCode)

    /** Creates a [FileDataSourceException]. */
    constructor(
        message: String?,
        cause: Throwable?,
        @PlaybackException.ErrorCode errorCode: Int
    ) : super(message, cause, errorCode)
  }

  /** [DataSource.Factory] for [FileDataSource] instances. */
  class Factory : DataSource.Factory {

    private var listener: TransferListener? = null

    /**
     * Sets a [TransferListener] for [FileDataSource] instances created by this factory.
     *
     * @param listener The [TransferListener].
     * @return This factory.
     */
    @CanIgnoreReturnValue
    fun setListener(listener: TransferListener?): Factory {
      this.listener = listener
      return this
    }

    override fun createDataSource(): FileDataSource {
      val dataSource = FileDataSource()
      if (listener != null) {
        dataSource.addTransferListener(listener)
      }
      return dataSource
    }
  }

  private var file: RandomAccessFile? = null
  private var uri: Uri? = null
  private var bytesRemaining: Long = 0
  private var opened: Boolean = false

  @Throws(FileDataSourceException::class)
  override fun open(dataSpec: DataSpec?): Long {
    val spec = checkNotNull(dataSpec)
    val dataUri = spec.uri
    this.uri = dataUri
    transferInitializing(spec)
    val localFile = openLocalFile(dataUri)
    this.file = localFile
    try {
      localFile.seek(spec.position)
      bytesRemaining =
          if (spec.length == C.LENGTH_UNSET.toLong()) localFile.length() - spec.position else spec.length
    } catch (e: IOException) {
      throw FileDataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
    }
    if (bytesRemaining < 0) {
      throw FileDataSourceException(
          /* message= */ null,
          /* cause= */ null,
          PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
    }

    opened = true
    transferStarted(spec)

    return bytesRemaining
  }

  @Throws(FileDataSourceException::class)
  override fun read(buffer: ByteArray?, offset: Int, length: Int): Int {
    if (length == 0) {
      return 0
    } else if (bytesRemaining == 0L) {
      return C.RESULT_END_OF_INPUT
    } else {
      val bytesRead: Int
      try {
        bytesRead = castNonNull(file)!!.read(buffer!!, offset, min(bytesRemaining, length.toLong()).toInt())
      } catch (e: IOException) {
        throw FileDataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
      }

      if (bytesRead > 0) {
        bytesRemaining -= bytesRead.toLong()
        bytesTransferred(bytesRead)
      }

      return bytesRead
    }
  }

  override fun getUri(): Uri? {
    return uri
  }

  @Throws(FileDataSourceException::class)
  override fun close() {
    uri = null
    try {
      file?.close()
    } catch (e: IOException) {
      throw FileDataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
    } finally {
      file = null
      if (opened) {
        opened = false
        transferEnded()
      }
    }
  }

  companion object {
    @Throws(FileDataSourceException::class)
    private fun openLocalFile(uri: Uri): RandomAccessFile {
      try {
        return RandomAccessFile(Assertions.checkNotNull(uri.path), "r")
      } catch (e: FileNotFoundException) {
        if (!TextUtils.isEmpty(uri.query) || !TextUtils.isEmpty(uri.fragment)) {
          throw FileDataSourceException(
              String.format(
                  "uri has query and/or fragment, which are not supported. Did you call Uri.parse()" +
                      " on a string containing '?' or '#'? Use Uri.fromFile(new File(path)) to" +
                      " avoid this. path=%s,query=%s,fragment=%s",
                  uri.path, uri.query, uri.fragment),
              e,
              PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK)
        }

        throw FileDataSourceException(
            e,
            if (android.os.Build.VERSION.SDK_INT >= 21 && Api21.isPermissionError(e.cause))
              PlaybackException.ERROR_CODE_IO_NO_PERMISSION
            else
              PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
      } catch (e: SecurityException) {
        throw FileDataSourceException(e, PlaybackException.ERROR_CODE_IO_NO_PERMISSION)
      } catch (e: RuntimeException) {
        throw FileDataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
      }
    }

    @RequiresApi(21)
    private object Api21 {
      @DoNotInline
      fun isPermissionError(e: Throwable?): Boolean {
        return e is ErrnoException && e.errno == OsConstants.EACCES
      }
    }
  }
}
