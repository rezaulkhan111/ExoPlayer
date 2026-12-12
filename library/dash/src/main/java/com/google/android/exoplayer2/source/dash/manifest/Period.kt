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
import java.util.Collections

/** Encapsulates media content components over a contiguous period of time. */
open class Period @JvmOverloads constructor(
    /** The period identifier, if one exists. */
    @JvmField val id: String?,
    /** The start time of the period in milliseconds, relative to the start of the manifest. */
    @JvmField val startMs: Long,
    adaptationSets: List<AdaptationSet>,
    eventStreams: List<EventStream> = Collections.emptyList(),
    /** The asset identifier for this period, if one exists */
    @JvmField val assetIdentifier: Descriptor? = null
) {

  /** The adaptation sets belonging to the period. */
  @JvmField val adaptationSets: List<AdaptationSet> = Collections.unmodifiableList(adaptationSets)

  /** The event stream belonging to the period. */
  @JvmField val eventStreams: List<EventStream> = Collections.unmodifiableList(eventStreams)

  /**
   * Returns the index of the first adaptation set of a given type, or [C.INDEX_UNSET] if no
   * adaptation set of the specified type exists.
   *
   * @param type An adaptation set type.
   * @return The index of the first adaptation set of the specified type, or [C.INDEX_UNSET].
   */
  fun getAdaptationSetIndex(type: Int): Int {
    val adaptationCount = adaptationSets.size
    for (i in 0 until adaptationCount) {
      if (adaptationSets[i].type == type) {
        return i
      }
    }
    return C.INDEX_UNSET
  }
}
