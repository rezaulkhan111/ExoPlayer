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
package com.google.android.exoplayer2.text.subrip

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.text.Cue
import com.google.android.exoplayer2.text.Subtitle
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Util

/** A representation of a SubRip subtitle. */
internal class SubripSubtitle(
    private val cues: Array<Cue>,
    private val cueTimesUs: LongArray
) : Subtitle {

  override fun getNextEventTimeIndex(timeUs: Long): Int {
    val index = Util.binarySearchCeil(cueTimesUs, timeUs, false, false)
    return if (index < cueTimesUs.size) index else C.INDEX_UNSET
  }

  override fun getEventTimeCount(): Int {
    return cueTimesUs.size
  }

  override fun getEventTime(index: Int): Long {
    checkArgument(index >= 0)
    checkArgument(index < cueTimesUs.size)
    return cueTimesUs[index]
  }

  override fun getCues(timeUs: Long): List<Cue> {
    val index = Util.binarySearchFloor(cueTimesUs, timeUs, true, false)
    return if (index == -1 || cues[index] == Cue.EMPTY) {
      emptyList()
    } else {
      listOf(cues[index])
    }
  }
}
