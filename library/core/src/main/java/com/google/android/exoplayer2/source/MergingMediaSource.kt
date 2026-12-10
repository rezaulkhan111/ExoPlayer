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

import androidx.annotation.IntDef
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.common.collect.Multimap
import com.google.common.collect.MultimapBuilder
import java.io.IOException
import java.util.ArrayList
import java.util.Arrays
import java.util.Collections
import java.util.HashMap
import kotlin.math.min

/**
 * Merges multiple [MediaSource]s.
 *
 * The [Timeline]s of the sources being merged must have the same number of periods.
 */
class MergingMediaSource @JvmOverloads constructor(
    private val adjustPeriodTimeOffsets: Boolean = false,
    private val clipDurations: Boolean = false,
    private val compositeSequenceableLoaderFactory: CompositeSequenceableLoaderFactory =
        DefaultCompositeSequenceableLoaderFactory(),
    vararg mediaSources: MediaSource,
) : CompositeMediaSource<Int?>() {

    /** Thrown when a [MergingMediaSource] cannot merge its sources. */
    class IllegalMergeException(
        /** The reason the merge failed. */
        @param:Reason @field:Reason @JvmField val reason: Int,
    ) : IOException() {

        /** The reason the merge failed. One of [REASON_PERIOD_COUNT_MISMATCH]. */
        @MustBeDocumented
        @Retention(AnnotationRetention.SOURCE)
        @Target(
            AnnotationTarget.FIELD,
            AnnotationTarget.FUNCTION,
            AnnotationTarget.PROPERTY_GETTER,
            AnnotationTarget.PROPERTY_SETTER,
            AnnotationTarget.VALUE_PARAMETER,
            AnnotationTarget.LOCAL_VARIABLE,
            AnnotationTarget.TYPE,
        )
        @IntDef(REASON_PERIOD_COUNT_MISMATCH)
        annotation class Reason

        companion object {
            /** The sources have different period counts. */
            const val REASON_PERIOD_COUNT_MISMATCH = 0
        }
    }

    private val mediaSources: Array<out MediaSource> = mediaSources
    private val timelines: Array<Timeline?> = arrayOfNulls(mediaSources.size)
    private val pendingTimelineSources: ArrayList<MediaSource> = ArrayList(mediaSources.toList())
    private val clippedDurationsUs: HashMap<Any, Long> = HashMap()
    private val clippedMediaPeriods: Multimap<Any, ClippingMediaPeriod> =
        MultimapBuilder.hashKeys().arrayListValues().build()

    private var periodCount: Int = PERIOD_COUNT_UNSET
    private var periodTimeOffsetsUs: Array<LongArray> = emptyArray()

    private var mergeError: IllegalMergeException? = null

    constructor(
        vararg mediaSources: MediaSource,
    ) : this(
        /* adjustPeriodTimeOffsets= */ false,
        /* clipDurations= */ false,
        DefaultCompositeSequenceableLoaderFactory(),
        *mediaSources,
    )

    constructor(
        adjustPeriodTimeOffsets: Boolean,
        vararg mediaSources: MediaSource,
    ) : this(
        adjustPeriodTimeOffsets,
        /* clipDurations= */ false,
        DefaultCompositeSequenceableLoaderFactory(),
        *mediaSources,
    )

    override fun getMediaItem(): MediaItem {
        return if (mediaSources.isNotEmpty()) mediaSources[0].getMediaItem()!! else EMPTY_MEDIA_ITEM
    }

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        super.prepareSourceInternal(mediaTransferListener)
        for (i in mediaSources.indices) {
            prepareChildSource(i, mediaSources[i])
        }
    }

    @Throws(IOException::class)
    override fun maybeThrowSourceInfoRefreshError() {
        if (mergeError != null) {
            throw mergeError!!
        }
        super.maybeThrowSourceInfoRefreshError()
    }

    override fun createPeriod(
        id: MediaSource.MediaPeriodId?,
        allocator: Allocator?,
        startPositionUs: Long,
    ): MediaPeriod {
        val validId = checkNotNull(id)!!
        val periods = arrayOfNulls<MediaPeriod>(mediaSources.size)
        val periodIndex = timelines[0]!!.getIndexOfPeriod(validId.periodUid)
        for (i in periods.indices) {
            val childMediaPeriodId =
                validId.copyWithPeriodUid(checkNotNull(timelines[i]!!.getUidOfPeriod(periodIndex))!!)
            periods[i] =
                mediaSources[i].createPeriod(
                    childMediaPeriodId, allocator, startPositionUs - periodTimeOffsetsUs[periodIndex][i],
                )
        }
        @Suppress("UNCHECKED_CAST")
        var mediaPeriod: MediaPeriod =
            MergingMediaPeriod(
                compositeSequenceableLoaderFactory, periodTimeOffsetsUs[periodIndex], *(periods as Array<MediaPeriod>),
            )
        if (clipDurations) {
            mediaPeriod =
                ClippingMediaPeriod(
                    mediaPeriod,
                    /* enableInitialDiscontinuity= */ true,
                    /* startUs= */ 0,
                    /* endUs= */ checkNotNull(clippedDurationsUs[validId.periodUid])!!,
                )
            clippedMediaPeriods.put(validId.periodUid, mediaPeriod)
        }
        return mediaPeriod
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod?) {
        var validPeriod = checkNotNull(mediaPeriod)!!
        if (clipDurations) {
            val clippingMediaPeriod = validPeriod as ClippingMediaPeriod
            for (entry in clippedMediaPeriods.entries()) {
                if (entry.value == clippingMediaPeriod) {
                    clippedMediaPeriods.remove(entry.key, entry.value)
                    break
                }
            }
            validPeriod = clippingMediaPeriod.mediaPeriod
        }
        val mergingPeriod = validPeriod as MergingMediaPeriod
        for (i in mediaSources.indices) {
            mediaSources[i].releasePeriod(mergingPeriod.getChildPeriod(i))
        }
    }

    override fun releaseSourceInternal() {
        super.releaseSourceInternal()
        Arrays.fill(timelines, null)
        periodCount = PERIOD_COUNT_UNSET
        mergeError = null
        pendingTimelineSources.clear()
        Collections.addAll(pendingTimelineSources, *mediaSources)
    }

    override fun onChildSourceInfoRefreshed(
        childSourceId: Int?,
        mediaSource: MediaSource,
        newTimeline: Timeline,
    ) {
        if (mergeError != null) {
            return
        }
        if (periodCount == PERIOD_COUNT_UNSET) {
            periodCount = newTimeline.periodCount
        } else if (newTimeline.periodCount != periodCount) {
            mergeError = IllegalMergeException(IllegalMergeException.REASON_PERIOD_COUNT_MISMATCH)
            return
        }
        if (periodTimeOffsetsUs.isEmpty()) {
            periodTimeOffsetsUs = Array(periodCount) { LongArray(timelines.size) }
        }
        pendingTimelineSources.remove(mediaSource)
        timelines[checkNotNull(childSourceId)!!] = newTimeline
        if (pendingTimelineSources.isEmpty()) {
            if (adjustPeriodTimeOffsets) {
                computePeriodTimeOffsets()
            }
            var mergedTimeline = checkNotNull(timelines[0])!!
            if (clipDurations) {
                updateClippedDuration()
                mergedTimeline = ClippedTimeline(mergedTimeline, clippedDurationsUs)
            }
            refreshSourceInfo(mergedTimeline)
        }
    }

    override fun getMediaPeriodIdForChildMediaPeriodId(
        childSourceId: Int?,
        mediaPeriodId: MediaSource.MediaPeriodId,
    ): MediaSource.MediaPeriodId? {
        return if (childSourceId == 0) mediaPeriodId else null
    }

    private fun computePeriodTimeOffsets() {
        val period = Timeline.Period()
        for (periodIndex in 0 until periodCount) {
            val primaryWindowOffsetUs =
                -timelines[0]!!.getPeriod(periodIndex, period).positionInWindowUs
            for (timelineIndex in 1 until timelines.size) {
                val secondaryWindowOffsetUs =
                    -timelines[timelineIndex]!!.getPeriod(periodIndex, period).positionInWindowUs
                periodTimeOffsetsUs[periodIndex][timelineIndex] =
                    primaryWindowOffsetUs - secondaryWindowOffsetUs
            }
        }
    }

    private fun updateClippedDuration() {
        val period = Timeline.Period()
        for (periodIndex in 0 until periodCount) {
            var minDurationUs = C.TIME_END_OF_SOURCE
            for (timelineIndex in timelines.indices) {
                val durationUs = timelines[timelineIndex]!!.getPeriod(periodIndex, period).durationUs
                if (durationUs == C.TIME_UNSET) {
                    continue
                }
                val adjustedDurationUs = durationUs + periodTimeOffsetsUs[periodIndex][timelineIndex]
                if ((minDurationUs == C.TIME_END_OF_SOURCE) || (adjustedDurationUs < minDurationUs)) {
                    minDurationUs = adjustedDurationUs
                }
            }
            val periodUid = checkNotNull(timelines[0]!!.getUidOfPeriod(periodIndex))!!
            clippedDurationsUs[periodUid] = minDurationUs
            for (clippingMediaPeriod in clippedMediaPeriods.get(periodUid)) {
                clippingMediaPeriod.updateClipping(/* startUs= */ 0, /* endUs= */ minDurationUs)
            }
        }
    }

    private class ClippedTimeline(
        timeline: Timeline,
        clippedDurationsUs: Map<Any, Long>,
    ) : ForwardingTimeline(timeline) {

        private val periodDurationsUs: LongArray
        private val windowDurationsUs: LongArray

        init {
            val windowCount = timeline.windowCount
            windowDurationsUs = LongArray(timeline.windowCount)
            val window = Window()
            for (i in 0 until windowCount) {
                windowDurationsUs[i] = timeline.getWindow(i, window).durationUs
            }
            val periodCount = timeline.periodCount
            periodDurationsUs = LongArray(periodCount)
            val period = Period()
            for (i in 0 until periodCount) {
                timeline.getPeriod(i, period, /* setIds= */ true)
                val clippedDurationUs = checkNotNull(clippedDurationsUs[period.uid])!!
                periodDurationsUs[i] =
                    if (clippedDurationUs != C.TIME_END_OF_SOURCE) clippedDurationUs else period.durationUs
                if (period.durationUs != C.TIME_UNSET) {
                    windowDurationsUs[period.windowIndex] -= period.durationUs - periodDurationsUs[i]
                }
            }
        }

        override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
            super.getWindow(windowIndex, window, defaultPositionProjectionUs)
            window.durationUs = windowDurationsUs[windowIndex]
            window.defaultPositionUs =
                if ((window.durationUs == C.TIME_UNSET) || (window.defaultPositionUs == C.TIME_UNSET)) {
                    window.defaultPositionUs
                } else {
                    min(window.defaultPositionUs, window.durationUs)
                }
            return window
        }

        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
            super.getPeriod(periodIndex, period, setIds)
            period.durationUs = periodDurationsUs[periodIndex]
            return period
        }
    }

    companion object {
        private const val PERIOD_COUNT_UNSET = -1
        private val EMPTY_MEDIA_ITEM =
            MediaItem.Builder().setMediaId("MergingMediaSource").build()
    }
}
