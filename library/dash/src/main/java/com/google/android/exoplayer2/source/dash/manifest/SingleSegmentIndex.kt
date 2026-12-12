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

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.source.dash.DashSegmentIndex

/** A [DashSegmentIndex] that defines a single segment. */
internal class SingleSegmentIndex(private val uri: RangedUri) : DashSegmentIndex {

  override fun getSegmentNum(timeUs: Long, periodDurationUs: Long): Long {
    return 0
  }

  override fun getTimeUs(segmentNum: Long): Long {
    return 0
  }

  override fun getDurationUs(segmentNum: Long, periodDurationUs: Long): Long {
    return periodDurationUs
  }

  override fun getSegmentUrl(segmentNum: Long): RangedUri {
    return uri
  }

  override fun getFirstSegmentNum(): Long {
    return 0
  }

  override fun getFirstAvailableSegmentNum(periodDurationUs: Long, nowUnixTimeUs: Long): Long {
    return 0
  }

  override fun getSegmentCount(periodDurationUs: Long): Long {
    return 1
  }

  override fun getAvailableSegmentCount(periodDurationUs: Long, nowUnixTimeUs: Long): Long {
    return 1
  }

  override fun getNextSegmentAvailableTimeUs(periodDurationUs: Long, nowUnixTimeUs: Long): Long {
    return C.TIME_UNSET
  }

  override fun isExplicit(): Boolean {
    return true
  }
}
