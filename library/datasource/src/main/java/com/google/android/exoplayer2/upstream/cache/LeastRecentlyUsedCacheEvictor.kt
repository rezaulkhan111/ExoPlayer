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
import java.util.TreeSet

/** Evicts least recently used cache files first. */
class LeastRecentlyUsedCacheEvictor(private val maxBytes: Long) : CacheEvictor {

  private val leastRecentlyUsed: TreeSet<CacheSpan> = TreeSet { lhs, rhs -> compare(lhs, rhs) }
  private var currentSize: Long = 0

  override fun requiresCacheSpanTouches(): Boolean {
    return true
  }

  override fun onCacheInitialized() {
    // Do nothing.
  }

  override fun onStartFile(cache: Cache?, key: String?, position: Long, length: Long) {
    if (length != C.LENGTH_UNSET.toLong()) {
      evictCache(cache!!, length)
    }
  }

  override fun onSpanAdded(cache: Cache?, span: CacheSpan?) {
    val nonNullSpan = span!!
    leastRecentlyUsed.add(nonNullSpan)
    currentSize += nonNullSpan.length
    evictCache(cache!!, 0)
  }

  override fun onSpanRemoved(cache: Cache?, span: CacheSpan?) {
    val nonNullSpan = span!!
    leastRecentlyUsed.remove(nonNullSpan)
    currentSize -= nonNullSpan.length
  }

  override fun onSpanTouched(cache: Cache?, oldSpan: CacheSpan?, newSpan: CacheSpan?) {
    onSpanRemoved(cache, oldSpan)
    onSpanAdded(cache, newSpan)
  }

  private fun evictCache(cache: Cache, requiredSpace: Long) {
    while (currentSize + requiredSpace > maxBytes && leastRecentlyUsed.isNotEmpty()) {
      cache.removeSpan(leastRecentlyUsed.first())
    }
  }

  companion object {
    private fun compare(lhs: CacheSpan, rhs: CacheSpan): Int {
      val lastTouchTimestampDelta = lhs.lastTouchTimestamp - rhs.lastTouchTimestamp
      if (lastTouchTimestampDelta == 0L) {
        return lhs.compareTo(rhs)
      }
      return if (lhs.lastTouchTimestamp < rhs.lastTouchTimestamp) -1 else 1
    }
  }
}
