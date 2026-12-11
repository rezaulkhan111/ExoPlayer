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
package com.google.android.exoplayer2.source.dash

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.extractor.ChunkIndex
import com.google.android.exoplayer2.source.dash.manifest.RangedUri

/**
 * An implementation of [DashSegmentIndex] that wraps a [ChunkIndex] parsed from a media
 * stream.
 */
class DashWrappingSegmentIndex(
    private val chunkIndex: ChunkIndex,
    private val timeOffsetUs: Long
) : DashSegmentIndex {

  override fun getFirstSegmentNum(): Long {
    return 0
  }

  override fun getFirstAvailableSegmentNum(periodDurationUs: Long, nowUnixTimeUs: Long): Long {
    return 0
  }

  override fun getSegmentCount(periodDurationUs: Long): Long {
    return chunkIndex.length.toLong()
  }

  override fun getAvailableSegmentCount(periodDurationUs: Long, nowUnixTimeUs: Long): Long {
    return chunkIndex.length.toLong()
  }

  override fun getNextSegmentAvailableTimeUs(periodDurationUs: Long, nowUnixTimeUs: Long): Long {
    return C.TIME_UNSET
  }

  override fun getTimeUs(segmentNum: Long): Long {
    return chunkIndex.timesUs[segmentNum.toInt()] - timeOffsetUs
  }

  override fun getDurationUs(segmentNum: Long, periodDurationUs: Long): Long {
    return chunkIndex.durationsUs[segmentNum.toInt()]
  }

  override fun getSegmentUrl(segmentNum: Long): RangedUri {
    val index = segmentNum.toInt()
    return RangedUri(
        /* referenceUri= */ null, chunkIndex.offsets[index], chunkIndex.sizes[index].toLong())
  }

  override fun getSegmentNum(timeUs: Long, periodDurationUs: Long): Long {
    return chunkIndex.getChunkIndex(timeUs + timeOffsetUs).toLong()
  }

  override fun isExplicit(): Boolean {
    return true
  }
}
