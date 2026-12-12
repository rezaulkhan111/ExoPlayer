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
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Util
import java.io.File
import java.util.regex.Pattern

/** A [CacheSpan] that encodes metadata into the names of the underlying cache files. */
internal class SimpleCacheSpan private constructor(
    key: String,
    position: Long,
    length: Long,
    lastTouchTimestamp: Long,
    file: File?
) : CacheSpan(key, position, length, lastTouchTimestamp, file) {

  /**
   * Returns a copy of this CacheSpan with a new file and last touch timestamp.
   *
   * @param file The new file.
   * @param lastTouchTimestamp The new last touch time.
   * @return A copy with the new file and last touch timestamp.
   * @throws IllegalStateException If called on a non-cached span (i.e. [isCached] is false).
   */
  fun copyWithFileAndLastTouchTimestamp(file: File, lastTouchTimestamp: Long): SimpleCacheSpan {
    Assertions.checkState(isCached)
    return SimpleCacheSpan(key, position, length, lastTouchTimestamp, file)
  }

  companion object {
    internal const val COMMON_SUFFIX = ".exo"
    private const val SUFFIX = ".v3$COMMON_SUFFIX"
    private val CACHE_FILE_PATTERN_V1: Pattern =
        Pattern.compile("^(.+)\\.(\\d+)\\.(\\d+)\\.v1\\.exo$", Pattern.DOTALL)
    private val CACHE_FILE_PATTERN_V2: Pattern =
        Pattern.compile("^(.+)\\.(\\d+)\\.(\\d+)\\.v2\\.exo$", Pattern.DOTALL)
    private val CACHE_FILE_PATTERN_V3: Pattern =
        Pattern.compile("^(\\d+)\\.(\\d+)\\.(\\d+)\\.v3\\.exo$", Pattern.DOTALL)

    /**
     * Returns a new [File] instance from `cacheDir`, `id`, `position`, `timestamp`.
     */
    @JvmStatic
    fun getCacheFile(cacheDir: File, id: Int, position: Long, timestamp: Long): File {
      return File(cacheDir, "$id.$position.$timestamp$SUFFIX")
    }

    /**
     * Creates a lookup span.
     */
    @JvmStatic
    fun createLookup(key: String, position: Long): SimpleCacheSpan {
      return SimpleCacheSpan(key, position, C.LENGTH_UNSET.toLong(), C.TIME_UNSET, null)
    }

    /**
     * Creates a hole span.
     */
    @JvmStatic
    fun createHole(key: String, position: Long, length: Long): SimpleCacheSpan {
      return SimpleCacheSpan(key, position, length, C.TIME_UNSET, null)
    }

    /**
     * Creates a cache span from an underlying cache file. Upgrades the file if necessary.
     */
    @JvmStatic
    fun createCacheEntry(
        file: File,
        length: Long,
        index: CachedContentIndex
    ): SimpleCacheSpan? {
      return createCacheEntry(file, length, /* lastTouchTimestamp= */ C.TIME_UNSET, index)
    }

    /**
     * Creates a cache span from an underlying cache file. Upgrades the file if necessary.
     */
    @JvmStatic
    fun createCacheEntry(
        file: File,
        length: Long,
        lastTouchTimestamp: Long,
        index: CachedContentIndex
    ): SimpleCacheSpan? {
      var currentFile = file
      var name = currentFile.name
      if (!name.endsWith(SUFFIX)) {
        val upgradedFile = upgradeFile(currentFile, index) ?: return null
        currentFile = upgradedFile
        name = currentFile.name
      }

      val matcher = CACHE_FILE_PATTERN_V3.matcher(name)
      if (!matcher.matches()) {
        return null
      }

      val id = Assertions.checkNotNull(matcher.group(1))!!.toInt()
      val key = index.getKeyForId(id) ?: return null

      var actualLength = length
      if (actualLength == C.LENGTH_UNSET.toLong()) {
        actualLength = currentFile.length()
      }
      if (actualLength == 0L) {
        return null
      }

      val position = Assertions.checkNotNull(matcher.group(2))!!.toLong()
      var timestamp = lastTouchTimestamp
      if (timestamp == C.TIME_UNSET) {
        timestamp = Assertions.checkNotNull(matcher.group(3))!!.toLong()
      }
      return SimpleCacheSpan(key, position, actualLength, timestamp, currentFile)
    }

    private fun upgradeFile(file: File, index: CachedContentIndex): File? {
      var key: String? = null
      val filename = file.name
      var matcher = CACHE_FILE_PATTERN_V2.matcher(filename)
      if (matcher.matches()) {
        key = Util.unescapeFileName(Assertions.checkNotNull(matcher.group(1))!!)
      } else {
        matcher = CACHE_FILE_PATTERN_V1.matcher(filename)
        if (matcher.matches()) {
          key = Assertions.checkNotNull(matcher.group(1))!!
        }
      }

      if (key == null) {
        return null
      }

      val newCacheFile =
          getCacheFile(
              Assertions.checkStateNotNull(file.parentFile)!!,
              index.assignIdForKey(key),
              Assertions.checkNotNull(matcher.group(2))!!.toLong(),
              Assertions.checkNotNull(matcher.group(3))!!.toLong())
      if (!file.renameTo(newCacheFile)) {
        return null
      }
      return newCacheFile
    }
  }
}
