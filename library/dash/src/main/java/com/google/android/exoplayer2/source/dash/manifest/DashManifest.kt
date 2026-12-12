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

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.offline.FilterableManifest
import com.google.android.exoplayer2.offline.StreamKey
import com.google.android.exoplayer2.util.Util
import java.util.ArrayList
import java.util.Collections
import java.util.LinkedList

/**
 * Represents a DASH media presentation description (mpd), as defined by ISO/IEC 23009-1:2014
 * Section 5.3.1.2.
 */
open class DashManifest(
    /**
     * The `availabilityStartTime` value in milliseconds since epoch, or [C.TIME_UNSET] if
     * not present.
     */
    @JvmField val availabilityStartTimeMs: Long,
    /**
     * The duration of the presentation in milliseconds, or [C.TIME_UNSET] if not applicable.
     */
    @JvmField val durationMs: Long,
    /** The `minBufferTime` value in milliseconds, or [C.TIME_UNSET] if not present. */
    @JvmField val minBufferTimeMs: Long,
    /** Whether the manifest has value "dynamic" for the `type` attribute. */
    @JvmField val dynamic: Boolean,
    /**
     * The `minimumUpdatePeriod` value in milliseconds, or [C.TIME_UNSET] if not
     * applicable.
     */
    @JvmField val minUpdatePeriodMs: Long,
    /**
     * The `timeShiftBufferDepth` value in milliseconds, or [C.TIME_UNSET] if not present.
     */
    @JvmField val timeShiftBufferDepthMs: Long,
    /**
     * The `suggestedPresentationDelay` value in milliseconds, or [C.TIME_UNSET] if not
     * present.
     */
    @JvmField val suggestedPresentationDelayMs: Long,
    /**
     * The `publishTime` value in milliseconds since epoch, or [C.TIME_UNSET] if not
     * present.
     */
    @JvmField val publishTimeMs: Long,
    /** The [ProgramInformation], or null if not present. */
    @JvmField val programInformation: ProgramInformation?,
    /**
     * The [UtcTimingElement], or null if not present. Defined in DVB A168:7/2016, Section
     * 4.7.2.
     */
    @JvmField val utcTiming: UtcTimingElement?,
    /** The [ServiceDescriptionElement], or null if not present. */
    @JvmField val serviceDescription: ServiceDescriptionElement?,
    /** The location of this manifest, or null if not present. */
    @JvmField val location: Uri?,
    periods: List<Period>?
) : FilterableManifest<DashManifest> {

  private val periods: List<Period> = periods ?: Collections.emptyList()

  val periodCount: Int
    get() = periods.size

  fun getPeriod(index: Int): Period {
    return periods[index]
  }

  fun getPeriodDurationMs(index: Int): Long {
    return if (index == periods.size - 1) {
      if (durationMs == C.TIME_UNSET) C.TIME_UNSET else durationMs - periods[index].startMs
    } else {
      periods[index + 1].startMs - periods[index].startMs
    }
  }

  fun getPeriodDurationUs(index: Int): Long {
    return Util.msToUs(getPeriodDurationMs(index))
  }

  override fun copy(streamKeys: List<StreamKey?>?): DashManifest {
    val nonNullKeys = streamKeys?.filterNotNull() ?: emptyList()
    val keys = LinkedList(nonNullKeys)
    Collections.sort(keys)
    keys.add(StreamKey(-1, -1, -1)) // Add a stopper key to the end

    val copyPeriods = ArrayList<Period>()
    var shiftMs: Long = 0
    for (periodIndex in 0 until periodCount) {
      if (keys.peek()!!.periodIndex != periodIndex) {
        // No representations selected in this period.
        val periodDurationMs = getPeriodDurationMs(periodIndex)
        if (periodDurationMs != C.TIME_UNSET) {
          shiftMs += periodDurationMs
        }
      } else {
        val period = getPeriod(periodIndex)
        val copyAdaptationSets = copyAdaptationSets(period.adaptationSets, keys)
        val copiedPeriod =
            Period(
                period.id, period.startMs - shiftMs, copyAdaptationSets, period.eventStreams)
        copyPeriods.add(copiedPeriod)
      }
    }
    val newDuration = if (durationMs != C.TIME_UNSET) durationMs - shiftMs else C.TIME_UNSET
    return DashManifest(
        availabilityStartTimeMs,
        newDuration,
        minBufferTimeMs,
        dynamic,
        minUpdatePeriodMs,
        timeShiftBufferDepthMs,
        suggestedPresentationDelayMs,
        publishTimeMs,
        programInformation,
        utcTiming,
        serviceDescription,
        location,
        copyPeriods)
  }

  companion object {
    private fun copyAdaptationSets(
        adaptationSets: List<AdaptationSet>,
        keys: LinkedList<StreamKey>
    ): ArrayList<AdaptationSet> {
      var key = keys.poll()!!
      val periodIndex = key.periodIndex
      val copyAdaptationSets = ArrayList<AdaptationSet>()
      do {
        val adaptationSetIndex = key.groupIndex
        val adaptationSet = adaptationSets[adaptationSetIndex]

        val representations = adaptationSet.representations
        val copyRepresentations = ArrayList<Representation>()
        do {
          val representation = representations[key.streamIndex]
          copyRepresentations.add(representation)
          key = keys.poll()!!
        } while (key.periodIndex == periodIndex && key.groupIndex == adaptationSetIndex)

        copyAdaptationSets.add(
            AdaptationSet(
                adaptationSet.id,
                adaptationSet.type,
                copyRepresentations,
                adaptationSet.accessibilityDescriptors,
                adaptationSet.essentialProperties,
                adaptationSet.supplementalProperties))
      } while (key.periodIndex == periodIndex)
      // Add back the last key which doesn't belong to the period being processed
      keys.addFirst(key)
      return copyAdaptationSets
    }
  }
}
