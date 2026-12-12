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

import com.google.android.exoplayer2.PlaybackException
import java.io.IOException

/** Used to specify reason of a DataSource error. */
open class DataSourceException : IOException {

  /**
   * The reason of this [DataSourceException], should be one of the `ERROR_CODE_IO_*` in [PlaybackException.ErrorCode].
   */
  @JvmField @PlaybackException.ErrorCode val reason: Int

  /**
   * Constructs a DataSourceException.
   *
   * @param reason Reason of the error, should be one of the `ERROR_CODE_IO_*` in [PlaybackException.ErrorCode].
   */
  constructor(@PlaybackException.ErrorCode reason: Int) : super() {
    this.reason = reason
  }

  /**
   * Constructs a DataSourceException.
   *
   * @param cause The error cause.
   * @param reason Reason of the error, should be one of the `ERROR_CODE_IO_*` in [PlaybackException.ErrorCode].
   */
  constructor(cause: Throwable?, @PlaybackException.ErrorCode reason: Int) : super(cause) {
    this.reason = reason
  }

  /**
   * Constructs a DataSourceException.
   *
   * @param message The error message.
   * @param reason Reason of the error, should be one of the `ERROR_CODE_IO_*` in [PlaybackException.ErrorCode].
   */
  constructor(message: String?, @PlaybackException.ErrorCode reason: Int) : super(message) {
    this.reason = reason
  }

  /**
   * Constructs a DataSourceException.
   *
   * @param message The error message.
   * @param cause The error cause.
   * @param reason Reason of the error, should be one of the `ERROR_CODE_IO_*` in [PlaybackException.ErrorCode].
   */
  constructor(
      message: String?,
      cause: Throwable?,
      @PlaybackException.ErrorCode reason: Int
  ) : super(message, cause) {
    this.reason = reason
  }

  companion object {
    /**
     * Returns whether the given [IOException] was caused by a [DataSourceException] whose
     * [reason] is [PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE] in its
     * cause stack.
     */
    @JvmStatic
    fun isCausedByPositionOutOfRange(e: IOException): Boolean {
      var cause: Throwable? = e
      while (cause != null) {
        if (cause is DataSourceException) {
          if (cause.reason == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE) {
            return true
          }
        }
        cause = cause.cause
      }
      return false
    }

    /**
     * Indicates that the [position][DataSpec.position] of the request was outside the
     * bounds of the data.
     *
     * @deprecated Use [PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE].
     */
    @Deprecated("Use PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE.")
    @JvmField
    val POSITION_OUT_OF_RANGE = PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
  }
}
