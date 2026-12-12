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
package com.google.android.exoplayer2.upstream.cache

import com.google.android.exoplayer2.C
import java.io.File

/** Defines a span of data that may or may not be cached (as indicated by [isCached]). */
open class CacheSpan @JvmOverloads constructor(
    /** The cache key that uniquely identifies the resource. */
    @JvmField val key: String,
    /** The position of the [CacheSpan] in the resource. */
    @JvmField val position: Long,
    /**
     * The length of the [CacheSpan], or [C.LENGTH_UNSET] if this is an open-ended hole.
     */
    @JvmField val length: Long,
    /** The last touch timestamp, or [C.TIME_UNSET] if [isCached] is false. */
    @JvmField val lastTouchTimestamp: Long = C.TIME_UNSET,
    /** The file corresponding to this [CacheSpan], or null if [isCached] is false. */
    @JvmField val file: File? = null
) : Comparable<CacheSpan> {

  /** Whether the [CacheSpan] is cached. */
  @JvmField val isCached: Boolean = file != null

  /** Returns whether this is an open-ended [CacheSpan]. */
  val isOpenEnded: Boolean
    get() = length == C.LENGTH_UNSET.toLong()

  /** Returns whether this is a hole [CacheSpan]. */
  val isHoleSpan: Boolean
    get() = !isCached

  override fun compareTo(other: CacheSpan): Int {
    if (key != other.key) {
      return key.compareTo(other.key)
    }
    val startOffsetDiff = position - other.position
    return if (startOffsetDiff == 0L) 0 else if (startOffsetDiff < 0) -1 else 1
  }

  override fun toString(): String {
    return "[$position, $length]"
  }
}
