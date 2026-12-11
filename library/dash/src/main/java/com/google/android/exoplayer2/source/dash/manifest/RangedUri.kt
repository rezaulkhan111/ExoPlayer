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
package com.google.android.exoplayer2.source.dash.manifest

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.UriUtil

/** Defines a range of data located at a reference uri. */
class RangedUri(
    referenceUri: String?,
    /** The (zero based) index of the first byte of the range. */
    @JvmField val start: Long,
    /** The length of the range, or [C.LENGTH_UNSET] to indicate that the range is unbounded. */
    @JvmField val length: Long
) {

  private val referenceUri: String = referenceUri ?: ""
  private var hashCode: Int = 0

  /**
   * Returns the resolved [Uri] represented by the instance.
   *
   * @param baseUri The base Uri.
   * @return The [Uri] represented by the instance.
   */
  fun resolveUri(baseUri: String): Uri {
    return UriUtil.resolveToUri(baseUri, referenceUri)
  }

  /**
   * Returns the resolved uri represented by the instance as a string.
   *
   * @param baseUri The base Uri.
   * @return The uri represented by the instance.
   */
  fun resolveUriString(baseUri: String): String {
    return UriUtil.resolve(baseUri, referenceUri)
  }

  /**
   * Attempts to merge this [RangedUri] with another and an optional common base uri.
   *
   * <p>A merge is successful if both instances define the same [Uri] after resolution with
   * the base uri, and if one starts the byte after the other ends, forming a contiguous region with
   * no overlap.
   *
   * <p>If `other` is null then the merge is considered unsuccessful, and null is returned.
   *
   * @param other The [RangedUri] to merge.
   * @param baseUri The base Uri.
   * @return The merged [RangedUri] if the merge was successful. Null otherwise.
   */
  fun attemptMerge(other: RangedUri?, baseUri: String): RangedUri? {
    val resolvedUri = resolveUriString(baseUri)
    if (other == null || resolvedUri != other.resolveUriString(baseUri)) {
      return null
    } else if (length != C.LENGTH_UNSET.toLong() && start + length == other.start) {
      return RangedUri(
          resolvedUri,
          start,
          if (other.length == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else length + other.length)
    } else if (other.length != C.LENGTH_UNSET.toLong() && other.start + other.length == start) {
      return RangedUri(
          resolvedUri,
          other.start,
          if (length == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else other.length + length)
    } else {
      return null
    }
  }

  override fun hashCode(): Int {
    if (hashCode == 0) {
      var result = 17
      result = 31 * result + start.toInt()
      result = 31 * result + length.toInt()
      result = 31 * result + referenceUri.hashCode()
      hashCode = result
    }
    return hashCode
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) {
      return true
    }
    if (other == null || javaClass != other.javaClass) {
      return false
    }
    val that = other as RangedUri
    return this.start == that.start &&
        this.length == that.length &&
        referenceUri == that.referenceUri
  }

  override fun toString(): String {
    return "RangedUri(referenceUri=$referenceUri, start=$start, length=$length)"
  }
}
