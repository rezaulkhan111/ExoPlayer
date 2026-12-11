/*
 * Copyright 2021 The Android Open Source Project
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
package com.google.android.exoplayer2

import androidx.annotation.IntDef

/** A timeout of an operation on the ExoPlayer playback thread. */
class ExoTimeoutException(
    /** The operation on the ExoPlayer playback thread that timed out. */
    @TimeoutOperation @JvmField val timeoutOperation: Int
) : RuntimeException(getErrorMessage(timeoutOperation)) {

  /**
   * The operation which produced the timeout error. One of [TIMEOUT_OPERATION_RELEASE],
   * [TIMEOUT_OPERATION_SET_FOREGROUND_MODE], [TIMEOUT_OPERATION_DETACH_SURFACE] or
   * [TIMEOUT_OPERATION_UNDEFINED]. Note that new operations may be added in the future and
   * error handling should handle unknown operation values.
   */
  @MustBeDocumented
  @Retention(AnnotationRetention.SOURCE)
  @Target(
      AnnotationTarget.FIELD,
      AnnotationTarget.FUNCTION,
      AnnotationTarget.PROPERTY_GETTER,
      AnnotationTarget.PROPERTY_SETTER,
      AnnotationTarget.VALUE_PARAMETER,
      AnnotationTarget.LOCAL_VARIABLE,
      AnnotationTarget.TYPE
  )
  @IntDef(
      TIMEOUT_OPERATION_UNDEFINED,
      TIMEOUT_OPERATION_RELEASE,
      TIMEOUT_OPERATION_SET_FOREGROUND_MODE,
      TIMEOUT_OPERATION_DETACH_SURFACE
  )
  annotation class TimeoutOperation

  companion object {
    /** The operation where this error occurred is not defined. */
    const val TIMEOUT_OPERATION_UNDEFINED = 0

    /** The error occurred in [Player.release]. */
    const val TIMEOUT_OPERATION_RELEASE = 1

    /** The error occurred in [ExoPlayer.setForegroundMode]. */
    const val TIMEOUT_OPERATION_SET_FOREGROUND_MODE = 2

    /** The error occurred while detaching a surface from the player. */
    const val TIMEOUT_OPERATION_DETACH_SURFACE = 3

    private fun getErrorMessage(@TimeoutOperation timeoutOperation: Int): String {
      return when (timeoutOperation) {
        TIMEOUT_OPERATION_RELEASE -> "Player release timed out."
        TIMEOUT_OPERATION_SET_FOREGROUND_MODE -> "Setting foreground mode timed out."
        TIMEOUT_OPERATION_DETACH_SURFACE -> "Detaching surface timed out."
        TIMEOUT_OPERATION_UNDEFINED -> "Undefined timeout."
        else -> "Undefined timeout."
      }
    }
  }
}
