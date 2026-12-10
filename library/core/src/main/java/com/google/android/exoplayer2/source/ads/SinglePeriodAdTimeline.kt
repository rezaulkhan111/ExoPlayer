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
package com.google.android.exoplayer2.source.ads

import androidx.annotation.VisibleForTesting
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.source.ForwardingTimeline
import com.google.android.exoplayer2.util.Assertions.checkState

/** A [Timeline] for sources that have ads. */
@VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
class SinglePeriodAdTimeline(
    contentTimeline: Timeline,
    private val adPlaybackState: AdPlaybackState,
) : ForwardingTimeline(contentTimeline) {

    init {
        checkState(contentTimeline.periodCount == 1)
        checkState(contentTimeline.windowCount == 1)
    }

    override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
        timeline.getPeriod(periodIndex, period, setIds)
        val durationUs =
            if (period.durationUs == C.TIME_UNSET) adPlaybackState.contentDurationUs else period.durationUs
        period.set(
            period.id,
            period.uid,
            period.windowIndex,
            durationUs,
            period.positionInWindowUs,
            adPlaybackState,
            period.isPlaceholder,
        )
        return period
    }
}
