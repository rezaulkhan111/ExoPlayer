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
package com.google.android.exoplayer2.decoder

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.C.BufferFlags

/** Base class for buffers with flags. */
abstract class Buffer {

  private var flags: @C.BufferFlags Int = 0

  /** Clears the buffer. */
  open fun clear() {
    flags = 0
  }

  /** Returns whether the [C.BUFFER_FLAG_DECODE_ONLY] flag is set. */
  fun isDecodeOnly(): Boolean {
    return getFlag(C.BUFFER_FLAG_DECODE_ONLY)
  }

  /** Returns whether the [C.BUFFER_FLAG_FIRST_SAMPLE] flag is set. */
  fun isFirstSample(): Boolean {
    return getFlag(C.BUFFER_FLAG_FIRST_SAMPLE)
  }

  /** Returns whether the [C.BUFFER_FLAG_END_OF_STREAM] flag is set. */
  fun isEndOfStream(): Boolean {
    return getFlag(C.BUFFER_FLAG_END_OF_STREAM)
  }

  /** Returns whether the [C.BUFFER_FLAG_KEY_FRAME] flag is set. */
  fun isKeyFrame(): Boolean {
    return getFlag(C.BUFFER_FLAG_KEY_FRAME)
  }

  /** Returns whether the [C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA] flag is set. */
  fun hasSupplementalData(): Boolean {
    return getFlag(C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA)
  }

  /**
   * Replaces this buffer's flags with `flags`.
   *
   * @param flags The flags to set, which should be a combination of the `C.BUFFER_FLAG_*`
   *     constants.
   */
  fun setFlags(@C.BufferFlags flags: Int) {
    this.flags = flags
  }

  /**
   * Adds the `flag` to this buffer's flags.
   *
   * @param flag The flag to add to this buffer's flags, which should be one of the `C.BUFFER_FLAG_*`
   *     constants.
   */
  fun addFlag(@C.BufferFlags flag: Int) {
    flags = flags or flag
  }

  /**
   * Removes the `flag` from this buffer's flags, if it is set.
   *
   * @param flag The flag to remove.
   */
  fun clearFlag(@C.BufferFlags flag: Int) {
    flags = flags and flag.inv()
  }

  /**
   * Returns whether the specified flag has been set on this buffer.
   *
   * @param flag The flag to check.
   * @return Whether the flag is set.
   */
  protected fun getFlag(@C.BufferFlags flag: Int): Boolean {
    return (flags and flag) == flag
  }
}
