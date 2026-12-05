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
package com.google.android.exoplayer2.source

import com.google.android.exoplayer2.AbstractConcatenatedTimeline
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.source.ShuffleOrder.UnshuffledShuffleOrder
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkState
import java.util.HashMap

/**
 * Loops a [MediaSource] a specified number of times.
 *
 * @deprecated To loop a [MediaSource] indefinitely, use [Player.setRepeatMode]
 *     instead of this class.
 */
@Deprecated("To loop a MediaSource indefinitely, use Player.setRepeatMode instead.")
class LoopingMediaSource @JvmOverloads constructor(
    childSource: MediaSource,
    private val loopCount: Int = Int.MAX_VALUE,
) : WrappingMediaSource(MaskingMediaSource(childSource, /* useLazyPreparation= */ false)) {

    private val childMediaPeriodIdToMediaPeriodId: HashMap<MediaSource.MediaPeriodId, MediaSource.MediaPeriodId>
    private val mediaPeriodToChildMediaPeriodId: HashMap<MediaPeriod, MediaSource.MediaPeriodId>

    init {
        checkArgument(loopCount > 0)
        childMediaPeriodIdToMediaPeriodId = HashMap()
        mediaPeriodToChildMediaPeriodId = HashMap()
    }

    override fun getInitialTimeline(): Timeline? {
        val maskingMediaSource = mediaSource as MaskingMediaSource
        return if (loopCount != Int.MAX_VALUE) {
            LoopingTimeline(maskingMediaSource.timeline, loopCount)
        } else {
            InfinitelyLoopingTimeline(maskingMediaSource.timeline)
        }
    }

    override fun isSingleWindow(): Boolean {
        return false
    }

    override fun createPeriod(
        id: MediaSource.MediaPeriodId?,
        allocator: Allocator?,
        startPositionUs: Long,
    ): MediaPeriod? {
        if (id == null) return null
        if (loopCount == Int.MAX_VALUE) {
            return mediaSource.createPeriod(id, allocator, startPositionUs)
        }
        val childPeriodUid = AbstractConcatenatedTimeline.getChildPeriodUidFromConcatenatedUid(id.periodUid)
        val childMediaPeriodId = id.copyWithPeriodUid(childPeriodUid)
        childMediaPeriodIdToMediaPeriodId[childMediaPeriodId] = id
        val mediaPeriod = mediaSource.createPeriod(childMediaPeriodId, allocator, startPositionUs)!!
        mediaPeriodToChildMediaPeriodId[mediaPeriod] = childMediaPeriodId
        return mediaPeriod
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod?) {
        mediaSource.releasePeriod(mediaPeriod)
        val childMediaPeriodId = mediaPeriodToChildMediaPeriodId.remove(mediaPeriod)
        if (childMediaPeriodId != null) {
            childMediaPeriodIdToMediaPeriodId.remove(childMediaPeriodId)
        }
    }

    override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
        val loopingTimeline =
            if (loopCount != Int.MAX_VALUE) {
                LoopingTimeline(newTimeline, loopCount)
            } else {
                InfinitelyLoopingTimeline(newTimeline)
            }
        refreshSourceInfo(loopingTimeline)
    }

    override fun getMediaPeriodIdForChildMediaPeriodId(mediaPeriodId: MediaSource.MediaPeriodId): MediaSource.MediaPeriodId? {
        return if (loopCount != Int.MAX_VALUE) {
            childMediaPeriodIdToMediaPeriodId[mediaPeriodId]
        } else {
            mediaPeriodId
        }
    }

    private class LoopingTimeline(
        private val childTimeline: Timeline,
        private val loopCount: Int,
    ) : AbstractConcatenatedTimeline(/* isAtomic= */ false, UnshuffledShuffleOrder(loopCount)) {

        private val childPeriodCount: Int = childTimeline.periodCount
        private val childWindowCount: Int = childTimeline.windowCount

        init {
            if (childPeriodCount > 0) {
                checkState(
                    loopCount <= (Int.MAX_VALUE / childPeriodCount),
                    "LoopingMediaSource contains too many periods",
                )
            }
        }

        override val windowCount: Int
            get() = childWindowCount * loopCount

        override val periodCount: Int
            get() = childPeriodCount * loopCount

        override fun getChildIndexByPeriodIndex(periodIndex: Int): Int {
            return periodIndex / childPeriodCount
        }

        override fun getChildIndexByWindowIndex(windowIndex: Int): Int {
            return windowIndex / childWindowCount
        }

        override fun getChildIndexByChildUid(childUid: Any?): Int {
            if (childUid !is Int) {
                return C.INDEX_UNSET
            }
            return childUid
        }

        override fun getTimelineByChildIndex(childIndex: Int): Timeline {
            return childTimeline
        }

        override fun getFirstPeriodIndexByChildIndex(childIndex: Int): Int {
            return childIndex * childPeriodCount
        }

        override fun getFirstWindowIndexByChildIndex(childIndex: Int): Int {
            return childIndex * childWindowCount
        }

        override fun getChildUidByChildIndex(childIndex: Int): Any {
            return childIndex
        }
    }

    private class InfinitelyLoopingTimeline(timeline: Timeline) : ForwardingTimeline(timeline) {

        override fun getNextWindowIndex(
            windowIndex: Int,
            @Player.RepeatMode repeatMode: Int,
            shuffleModeEnabled: Boolean,
        ): Int {
            val childNextWindowIndex =
                timeline.getNextWindowIndex(windowIndex, repeatMode, shuffleModeEnabled)
            return if (childNextWindowIndex == C.INDEX_UNSET) {
                getFirstWindowIndex(shuffleModeEnabled)
            } else {
                childNextWindowIndex
            }
        }

        override fun getPreviousWindowIndex(
            windowIndex: Int,
            @Player.RepeatMode repeatMode: Int,
            shuffleModeEnabled: Boolean,
        ): Int {
            val childPreviousWindowIndex =
                timeline.getPreviousWindowIndex(windowIndex, repeatMode, shuffleModeEnabled)
            return if (childPreviousWindowIndex == C.INDEX_UNSET) {
                getLastWindowIndex(shuffleModeEnabled)
            } else {
                childPreviousWindowIndex
            }
        }
    }
}
