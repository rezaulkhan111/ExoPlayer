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

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.source.TrackGroup
import com.google.android.exoplayer2.source.chunk.MediaChunk
import com.google.android.exoplayer2.source.chunk.MediaChunkIterator

/** A [TrackSelection] consisting of a single track. */
class FixedTrackSelection @JvmOverloads constructor(
    group: TrackGroup,
    track: Int,
    type: Int = TrackSelection.TYPE_UNSET,
    private val reason: Int = C.SELECTION_REASON_UNKNOWN,
    private val data: Any? = null,
) : BaseTrackSelection(group, intArrayOf(track), type) {

    override fun updateSelectedTrack(
        playbackPositionUs: Long,
        bufferedDurationUs: Long,
        availableDurationUs: Long,
        queue: List<MediaChunk?>?,
        mediaChunkIterators: Array<MediaChunkIterator?>?,
    ) {
        // Do nothing.
    }

    override fun getSelectedIndex(): Int {
        return 0
    }

    override fun getSelectionReason(): Int {
        return reason
    }

    override fun getSelectionData(): Any? {
        return data
    }
}
