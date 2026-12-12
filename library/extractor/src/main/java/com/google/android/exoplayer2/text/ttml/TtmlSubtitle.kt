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
package com.google.android.exoplayer2.text.ttml

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.text.Cue
import com.google.android.exoplayer2.text.Subtitle
import com.google.android.exoplayer2.util.Util
import java.util.Collections

/** A representation of a TTML subtitle. */
internal class TtmlSubtitle(
    val root: TtmlNode,
    globalStyles: Map<String, TtmlStyle>?,
    private val regionMap: Map<String, TtmlRegion>,
    private val imageMap: Map<String, String>
) : Subtitle {

  val globalStyles: Map<String, TtmlStyle> =
      if (globalStyles != null) Collections.unmodifiableMap(globalStyles) else emptyMap()
  private val eventTimesUs: LongArray = root.eventTimesUs

  override fun getNextEventTimeIndex(timeUs: Long): Int {
    val index = Util.binarySearchCeil(eventTimesUs, timeUs, false, false)
    return if (index < eventTimesUs.size) index else C.INDEX_UNSET
  }

  override fun getEventTimeCount(): Int {
    return eventTimesUs.size
  }

  override fun getEventTime(index: Int): Long {
    return eventTimesUs[index]
  }

  override fun getCues(timeUs: Long): List<Cue> {
    return root.getCues(timeUs, globalStyles, regionMap, imageMap)
  }
}
