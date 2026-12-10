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

import com.google.android.exoplayer2.extractor.ChunkIndex
import com.google.android.exoplayer2.upstream.cache.Cache
import com.google.android.exoplayer2.upstream.cache.CacheSpan
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.Util
import java.util.Arrays
import java.util.TreeSet

/**
 * Utility class for efficiently tracking regions of data that are stored in a [Cache] for a
 * given cache key.
 */
class CachedRegionTracker(
    private val cache: Cache,
    private val cacheKey: String,
    private val chunkIndex: ChunkIndex,
) : Cache.Listener {

    private val regions = TreeSet<Region>()
    private val lookupRegion = Region(0, 0)

    init {
        synchronized(this) {
            val cacheSpans = cache.addListener(cacheKey, this)
            // Merge the spans into regions. mergeSpan is more efficient when merging from high to low,
            // which is why a descending iterator is used here.
            val spanIterator = cacheSpans?.descendingIterator()
            if (spanIterator != null) {
                while (spanIterator.hasNext()) {
                    val span = spanIterator.next() ?: continue
                    mergeSpan(span)
                }
            }
        }
    }

    fun release() {
        cache.removeListener(cacheKey, this)
    }

    /**
     * When provided with a byte offset, this method locates the cached region within which the offset
     * falls, and returns the approximate end position in milliseconds of that region. If the byte
     * offset does not fall within a cached region then [NOT_CACHED] is returned. If the cached
     * region extends to the end of the stream, [CACHED_TO_END] is returned.
     *
     * @param byteOffset The byte offset in the underlying stream.
     * @return The end position of the corresponding cache region, [NOT_CACHED], or [CACHED_TO_END].
     */
    @Synchronized
    fun getRegionEndTimeMs(byteOffset: Long): Int {
        lookupRegion.startOffset = byteOffset
        val floorRegion = regions.floor(lookupRegion)
        if (floorRegion == null ||
            (byteOffset > floorRegion.endOffset) ||
            (floorRegion.endOffsetIndex == -1)
        ) {
            return NOT_CACHED
        }
        val index = floorRegion.endOffsetIndex
        if (index == chunkIndex.length - 1 &&
            floorRegion.endOffset == (chunkIndex.offsets[index] + chunkIndex.sizes[index])
        ) {
            return CACHED_TO_END
        }
        val segmentFractionUs =
            (chunkIndex.durationsUs[index] * (floorRegion.endOffset - chunkIndex.offsets[index])) /
                chunkIndex.sizes[index]
        return ((chunkIndex.timesUs[index] + segmentFractionUs) / 1000).toInt()
    }

    @Synchronized
    override fun onSpanAdded(cache: Cache?, span: CacheSpan?) {
        if (span != null) {
            mergeSpan(span)
        }
    }

    @Synchronized
    override fun onSpanRemoved(cache: Cache?, span: CacheSpan?) {
        if (span == null) {
            return
        }
        val removedRegion = Region(span.position, span.position + span.length)

        // Look up a region this span falls into.
        val floorRegion = regions.floor(removedRegion)
        if (floorRegion == null) {
            Log.e(TAG, "Removed a span we were not aware of")
            return
        }

        // Remove it.
        regions.remove(floorRegion)

        // Add new floor and ceiling regions, if necessary.
        if (floorRegion.startOffset < removedRegion.startOffset) {
            val newFloorRegion = Region(floorRegion.startOffset, removedRegion.startOffset)

            val index = Arrays.binarySearch(chunkIndex.offsets, newFloorRegion.endOffset)
            newFloorRegion.endOffsetIndex = if (index < 0) -index - 2 else index
            regions.add(newFloorRegion)
        }

        if (floorRegion.endOffset > removedRegion.endOffset) {
            val newCeilingRegion = Region(removedRegion.endOffset + 1, floorRegion.endOffset)
            newCeilingRegion.endOffsetIndex = floorRegion.endOffsetIndex
            regions.add(newCeilingRegion)
        }
    }

    override fun onSpanTouched(cache: Cache?, oldSpan: CacheSpan?, newSpan: CacheSpan?) {
        // Do nothing.
    }

    private fun mergeSpan(span: CacheSpan) {
        val newRegion = Region(span.position, span.position + span.length)
        val floorRegion = regions.floor(newRegion)
        val ceilingRegion = regions.ceiling(newRegion)
        val floorConnects = regionsConnect(floorRegion, newRegion)
        val ceilingConnects = regionsConnect(newRegion, ceilingRegion)

        if (ceilingConnects) {
            if (floorConnects) {
                // Extend floorRegion to cover both newRegion and ceilingRegion.
                floorRegion!!.endOffset = ceilingRegion!!.endOffset
                floorRegion.endOffsetIndex = ceilingRegion.endOffsetIndex
            } else {
                // Extend newRegion to cover ceilingRegion. Add it.
                newRegion.endOffset = ceilingRegion!!.endOffset
                newRegion.endOffsetIndex = ceilingRegion.endOffsetIndex
                regions.add(newRegion)
            }
            regions.remove(ceilingRegion)
        } else if (floorConnects) {
            // Extend floorRegion to the right to cover newRegion.
            floorRegion!!.endOffset = newRegion.endOffset
            var index = floorRegion.endOffsetIndex
            while (index < chunkIndex.length - 1 &&
                (chunkIndex.offsets[index + 1] <= floorRegion.endOffset)
            ) {
                index++
            }
            floorRegion.endOffsetIndex = index
        } else {
            // This is a new region.
            val index = Arrays.binarySearch(chunkIndex.offsets, newRegion.endOffset)
            newRegion.endOffsetIndex = if (index < 0) -index - 2 else index
            regions.add(newRegion)
        }
    }

    private fun regionsConnect(lower: Region?, upper: Region?): Boolean {
        return lower != null && upper != null && lower.endOffset == upper.startOffset
    }

    private class Region(
        /** The first byte of the region (inclusive). */
        @JvmField var startOffset: Long,
        /** End offset of the region (exclusive). */
        @JvmField var endOffset: Long,
    ) : Comparable<Region> {

        /**
         * The index in chunkIndex that contains the end offset. May be -1 if the end offset comes
         * before the start of the first media chunk (i.e. if the end offset is within the stream
         * header).
         */
        @JvmField var endOffsetIndex: Int = 0

        override fun compareTo(other: Region): Int {
            return Util.compareLong(startOffset, other.startOffset)
        }
    }

    companion object {
        private const val TAG = "CachedRegionTracker"

        const val NOT_CACHED = -1
        const val CACHED_TO_END = -2
    }
}
