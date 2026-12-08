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
package com.google.android.exoplayer2.trackselection

import android.os.SystemClock
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.source.MediaSource.MediaPeriodId
import com.google.android.exoplayer2.source.TrackGroup
import com.google.android.exoplayer2.source.chunk.MediaChunk
import com.google.android.exoplayer2.source.chunk.MediaChunkIterator
import com.google.android.exoplayer2.upstream.BandwidthMeter
import java.util.Random

/** An [ExoTrackSelection] whose selected track is updated randomly. */
class RandomTrackSelection(
    group: TrackGroup,
    tracks: IntArray,
    type: Int,
    private val random: Random,
) : BaseTrackSelection(group, tracks, type) {

    /** Factory for [RandomTrackSelection] instances. */
    class Factory : ExoTrackSelection.Factory {

        private val random: Random

        constructor() {
            random = Random()
        }

        /**
         * @param seed A seed for the [Random] instance used by the factory.
         */
        constructor(seed: Int) {
            random = Random(seed.toLong())
        }

        override fun createTrackSelections(
            definitions: Array<ExoTrackSelection.Definition?>?,
            bandwidthMeter: BandwidthMeter?,
            mediaPeriodId: MediaPeriodId?,
            timeline: Timeline?,
        ): Array<ExoTrackSelection?>? {
            return TrackSelectionUtil.createTrackSelectionsForDefinitions(
                definitions,
            ) { definition ->
                RandomTrackSelection(
                    definition.group!!, definition.tracks!!, definition.type, random,
                )
            }
        }
    }

    private var selectedIndex: Int = random.nextInt(length)

    override fun updateSelectedTrack(
        playbackPositionUs: Long,
        bufferedDurationUs: Long,
        availableDurationUs: Long,
        queue: List<MediaChunk?>?,
        mediaChunkIterators: Array<MediaChunkIterator?>?,
    ) {
        // Count the number of allowed formats.
        val nowMs = SystemClock.elapsedRealtime()
        var allowedFormatCount = 0
        for (i in 0 until length) {
            if (!isBlacklisted(i, nowMs)) {
                allowedFormatCount++
            }
        }

        selectedIndex = random.nextInt(allowedFormatCount)
        if (allowedFormatCount != length) {
            // Adjust the format index to account for excluded formats.
            allowedFormatCount = 0
            for (i in 0 until length) {
                if (!isBlacklisted(i, nowMs) && (selectedIndex == allowedFormatCount++)) {
                    selectedIndex = i
                    return
                }
            }
        }
    }

    override fun getSelectedIndex(): Int {
        return selectedIndex
    }

    override fun getSelectionReason(): Int {
        return C.SELECTION_REASON_ADAPTIVE
    }

    override fun getSelectionData(): Any? {
        return null
    }
}
