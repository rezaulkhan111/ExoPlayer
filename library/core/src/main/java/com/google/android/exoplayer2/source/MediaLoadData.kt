/*
 * Copyright (C) 2017 The Android Open Source Project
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
package com.google.android.exoplayer2.source

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format

/** Descriptor for data being loaded or selected by a [MediaSource]. */
class MediaLoadData(
    /** The [DataType][C.DataType] data type. */
    @JvmField val dataType: Int,
    /**
     * One of the [track types][C.TrackType], which is a media track type if the data corresponds
     * to media of a specific type, or [C.TRACK_TYPE_UNKNOWN] otherwise.
     */
    @JvmField val trackType: Int,
    /**
     * The format of the track to which the data belongs. Null if the data does not belong to a
     * specific track.
     */
    @JvmField val trackFormat: Format?,
    /**
     * One of the [selection reasons][C.SelectionReason] if the data belongs to a track. [C.SELECTION_REASON_UNKNOWN] otherwise.
     */
    @JvmField val trackSelectionReason: Int,
    /**
     * Optional data associated with the selection of the track to which the data belongs. Null if the
     * data does not belong to a track.
     */
    @JvmField val trackSelectionData: Any?,
    /**
     * The start time of the media in the [MediaPeriod], or [C.TIME_UNSET] if the data
     * does not belong to a specific [MediaPeriod].
     */
    @JvmField val mediaStartTimeMs: Long,
    /**
     * The end time of the media in the [MediaPeriod], or [C.TIME_UNSET] if the data does
     * not belong to a specific [MediaPeriod] or the end time is unknown.
     */
    @JvmField val mediaEndTimeMs: Long,
) {
    /** Creates an instance with the given [dataType]. */
    constructor(dataType: Int) : this(
        dataType,
        /* trackType= */ C.TRACK_TYPE_UNKNOWN,
        /* trackFormat= */ null,
        /* trackSelectionReason= */ C.SELECTION_REASON_UNKNOWN,
        /* trackSelectionData= */ null,
        /* mediaStartTimeMs= */ C.TIME_UNSET,
        /* mediaEndTimeMs= */ C.TIME_UNSET,
    )
}
