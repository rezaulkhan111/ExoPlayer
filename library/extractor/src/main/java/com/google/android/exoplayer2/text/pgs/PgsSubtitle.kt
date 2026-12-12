/*
 * Copyright (C) 2018 The Android Open Source Project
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
package com.google.android.exoplayer2.text.pgs

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.text.Cue
import com.google.android.exoplayer2.text.Subtitle

/** A representation of a PGS subtitle. */
internal class PgsSubtitle(private val cues: List<Cue>) : Subtitle {

  override fun getNextEventTimeIndex(timeUs: Long): Int {
    return C.INDEX_UNSET
  }

  override fun getEventTimeCount(): Int {
    return 1
  }

  override fun getEventTime(index: Int): Long {
    return 0
  }

  override fun getCues(timeUs: Long): List<Cue> {
    return cues
  }
}
