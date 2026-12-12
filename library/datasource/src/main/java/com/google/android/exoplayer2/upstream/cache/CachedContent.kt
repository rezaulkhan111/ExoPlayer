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
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.Log
import java.io.File
import java.util.ArrayList
import java.util.TreeSet
import kotlin.math.max
import kotlin.math.min

/** Defines the cached content for a single resource. */
internal class CachedContent @JvmOverloads constructor(
    /** The cache id that uniquely identifies the resource. */
    @JvmField val id: Int,
    /** The cache key that uniquely identifies the resource. */
    @JvmField val key: String,
    metadata: DefaultContentMetadata = DefaultContentMetadata.EMPTY
) {

  /** The cached spans of this content. */
  private val cachedSpans: TreeSet<SimpleCacheSpan> = TreeSet()

  /** Currently locked ranges. */
  private val lockedRanges: ArrayList<Range> = ArrayList()

  /** Metadata values. */
  /** Returns the metadata. */
  var metadata: DefaultContentMetadata = metadata
    private set

  /** Returns whether the entire resource is fully unlocked. */
  val isFullyUnlocked: Boolean
    get() = lockedRanges.isEmpty()

  /** Returns whether there are any spans cached. */
  val isEmpty: Boolean
    get() = cachedSpans.isEmpty()

  /**
   * Applies `mutations` to the metadata.
   *
   * @return Whether `mutations` changed any metadata.
   */
  fun applyMetadataMutations(mutations: ContentMetadataMutations): Boolean {
    val oldMetadata = metadata
    metadata = metadata.copyWithMutationsApplied(mutations)
    return metadata != oldMetadata
  }

  /**
   * Returns whether the specified range of the resource is fully locked by a single lock.
   *
   * @param position The position of the range.
   * @param length The length of the range, or [C.LENGTH_UNSET] if unbounded.
   * @return Whether the range is fully locked by a single lock.
   */
  fun isFullyLocked(position: Long, length: Long): Boolean {
    for (i in 0 until lockedRanges.size) {
      if (lockedRanges[i].contains(position, length)) {
        return true
      }
    }
    return false
  }

  /**
   * Attempts to lock the specified range of the resource.
   *
   * @param position The position of the range.
   * @param length The length of the range, or [C.LENGTH_UNSET] if unbounded.
   * @return Whether the range was successfully locked.
   */
  fun lockRange(position: Long, length: Long): Boolean {
    for (i in 0 until lockedRanges.size) {
      if (lockedRanges[i].intersects(position, length)) {
        return false
      }
    }
    lockedRanges.add(Range(position, length))
    return true
  }

  /**
   * Unlocks the currently locked range starting at the specified position.
   *
   * @param position The starting position of the locked range.
   * @throws IllegalStateException If there was no locked range starting at the specified position.
   */
  fun unlockRange(position: Long) {
    for (i in 0 until lockedRanges.size) {
      if (lockedRanges[i].position == position) {
        lockedRanges.removeAt(i)
        return
      }
    }
    throw IllegalStateException()
  }

  /** Adds the given [SimpleCacheSpan] which contains a part of the content. */
  fun addSpan(span: SimpleCacheSpan) {
    cachedSpans.add(span)
  }

  /** Returns a set of all [SimpleCacheSpan]s. */
  fun getSpans(): TreeSet<SimpleCacheSpan> {
    return cachedSpans
  }

  /**
   * Returns the cache span corresponding to the provided range. See
   * [Cache.startReadWrite] for detailed descriptions of the returned spans.
   *
   * @param position The position of the span being requested.
   * @param length The length of the span, or [C.LENGTH_UNSET] if unbounded.
   * @return The corresponding cache [SimpleCacheSpan].
   */
  fun getSpan(position: Long, length: Long): SimpleCacheSpan {
    var queryLength = length
    val lookupSpan = SimpleCacheSpan.createLookup(key, position)
    val floorSpan = cachedSpans.floor(lookupSpan)
    if (floorSpan != null && floorSpan.position + floorSpan.length > position) {
      return floorSpan
    }
    val ceilSpan = cachedSpans.ceiling(lookupSpan)
    if (ceilSpan != null) {
      val holeLength = ceilSpan.position - position
      queryLength = if (queryLength == C.LENGTH_UNSET.toLong()) holeLength else min(holeLength, queryLength)
    }
    return SimpleCacheSpan.createHole(key, position, queryLength)
  }

  /**
   * Returns the length of continuously cached data starting from `position`, up to a maximum
   * of `maxLength`. If `position` isn't cached, then `-holeLength` is returned,
   * where `holeLength` is the length of continuously un-cached data starting from
   * `position`, up to a maximum of `maxLength`.
   *
   * @param position The starting position of the data.
   * @param length The maximum length of the data or hole to be returned.
   * @return The length of continuously cached data, or `-holeLength` if `position`
   *     isn't cached.
   */
  fun getCachedBytesLength(position: Long, length: Long): Long {
    checkArgument(position >= 0)
    checkArgument(length >= 0)
    val span = getSpan(position, length)
    if (span.isHoleSpan) {
      return -min(if (span.isOpenEnded) Long.MAX_VALUE else span.length, length)
    }
    var queryEndPosition = position + length
    if (queryEndPosition < 0) {
      queryEndPosition = Long.MAX_VALUE
    }
    var currentEndPosition = span.position + span.length
    if (currentEndPosition < queryEndPosition) {
      for (next in cachedSpans.tailSet(span, false)) {
        if (next.position > currentEndPosition) {
          break
        }
        currentEndPosition = max(currentEndPosition, next.position + next.length)
        if (currentEndPosition >= queryEndPosition) {
          break
        }
      }
    }
    return min(currentEndPosition - position, length)
  }

  /**
   * Sets the given span's last touch timestamp. The passed span becomes invalid after this call.
   *
   * @param cacheSpan Span to be copied and updated.
   * @param lastTouchTimestamp The new last touch timestamp.
   * @param updateFile Whether the span file should be renamed to have its timestamp match the new
   *     last touch time.
   * @return A span with the updated last touch timestamp.
   */
  fun setLastTouchTimestamp(
      cacheSpan: SimpleCacheSpan,
      lastTouchTimestamp: Long,
      updateFile: Boolean
  ): SimpleCacheSpan {
    checkState(cachedSpans.remove(cacheSpan))
    var file = checkNotNull(cacheSpan.file)!!
    if (updateFile) {
      val directory = checkNotNull(file.parentFile)!!
      val position = cacheSpan.position
      val newFile = SimpleCacheSpan.getCacheFile(directory, id, position, lastTouchTimestamp)
      if (file.renameTo(newFile)) {
        file = newFile
      } else {
        Log.w(TAG, "Failed to rename $file to $newFile")
      }
    }
    val newCacheSpan = cacheSpan.copyWithFileAndLastTouchTimestamp(file, lastTouchTimestamp)
    cachedSpans.add(newCacheSpan)
    return newCacheSpan
  }

  /** Removes the given span from cache. */
  fun removeSpan(span: CacheSpan): Boolean {
    if (cachedSpans.remove(span)) {
      val file = span.file
      if (file != null) {
        file.delete()
      }
      return true
    }
    return false
  }

  override fun hashCode(): Int {
    var result = id
    result = 31 * result + key.hashCode()
    result = 31 * result + metadata.hashCode()
    return result
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) {
      return true
    }
    if (other == null || javaClass != other.javaClass) {
      return false
    }
    val that = other as CachedContent
    return id == that.id &&
        key == that.key &&
        cachedSpans == that.cachedSpans &&
        metadata == that.metadata
  }

  private class Range(
      val position: Long,
      val length: Long
  ) {

    fun contains(otherPosition: Long, otherLength: Long): Boolean {
      return if (length == C.LENGTH_UNSET.toLong()) {
        otherPosition >= position
      } else if (otherLength == C.LENGTH_UNSET.toLong()) {
        false
      } else {
        position <= otherPosition && (otherPosition + otherLength) <= (position + length)
      }
    }

    fun intersects(otherPosition: Long, otherLength: Long): Boolean {
      return if (position <= otherPosition) {
        length == C.LENGTH_UNSET.toLong() || position + length > otherPosition
      } else {
        otherLength == C.LENGTH_UNSET.toLong() || otherPosition + otherLength > position
      }
    }
  }

  companion object {
    private const val TAG = "CachedContent"
  }
}
