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
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.Util
import java.io.IOException
import java.util.ArrayList
import kotlin.math.max
import kotlin.math.min

/**
 * [MediaSource] that wraps a source and clips its timeline based on specified start/end
 * positions. The wrapped source must consist of a single period.
 */
class ClippingMediaSource @JvmOverloads constructor(
    mediaSource: MediaSource,
    private val startUs: Long,
    private val endUs: Long,
    private val enableInitialDiscontinuity: Boolean = true,
    private val allowDynamicClippingUpdates: Boolean = false,
    private val relativeToDefaultPosition: Boolean = false,
) : WrappingMediaSource(checkNotNull(mediaSource)!!) {

    /** Thrown when a [ClippingMediaSource] cannot clip its wrapped source. */
    class IllegalClippingException(
        /** The reason clipping failed. */
        @param:Reason @field:Reason @JvmField val reason: Int,
    ) : IOException("Illegal clipping: " + getReasonDescription(reason)) {

        /** The reason clipping failed. One of [REASON_INVALID_PERIOD_COUNT], [REASON_NOT_SEEKABLE_TO_START] or [REASON_START_EXCEEDS_END]. */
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
        @IntDef(REASON_INVALID_PERIOD_COUNT, REASON_NOT_SEEKABLE_TO_START, REASON_START_EXCEEDS_END)
        annotation class Reason

        companion object {
            /** The wrapped source doesn't consist of a single period. */
            const val REASON_INVALID_PERIOD_COUNT = 0

            /** The wrapped source is not seekable and a non-zero clipping start position was specified. */
            const val REASON_NOT_SEEKABLE_TO_START = 1

            /** The wrapped source ends before the specified clipping start position. */
            const val REASON_START_EXCEEDS_END = 2

            private fun getReasonDescription(@Reason reason: Int): String {
                return when (reason) {
                    REASON_INVALID_PERIOD_COUNT -> "invalid period count"
                    REASON_NOT_SEEKABLE_TO_START -> "not seekable to start"
                    REASON_START_EXCEEDS_END -> "start exceeds end"
                    else -> "unknown"
                }
            }
        }
    }

    private val mediaPeriods: ArrayList<ClippingMediaPeriod> = ArrayList()
    private val window: Timeline.Window = Timeline.Window()

    private var clippingTimeline: ClippingTimeline? = null
    private var clippingError: IllegalClippingException? = null
    private var periodStartUs: Long = 0
    private var periodEndUs: Long = 0

    init {
        checkArgument(startUs >= 0)
    }

    constructor(
        mediaSource: MediaSource,
        durationUs: Long,
    ) : this(
        mediaSource,
        /* startPositionUs= */ 0,
        /* endPositionUs= */ durationUs,
        /* enableInitialDiscontinuity= */ true,
        /* allowDynamicClippingUpdates= */ false,
        /* relativeToDefaultPosition= */ true,
    )

    @Throws(IOException::class)
    override fun maybeThrowSourceInfoRefreshError() {
        if (clippingError != null) {
            throw clippingError!!
        }
        super.maybeThrowSourceInfoRefreshError()
    }

    override fun createPeriod(
        id: MediaSource.MediaPeriodId?,
        allocator: Allocator?,
        startPositionUs: Long,
    ): ClippingMediaPeriod {
        val mediaPeriod =
            ClippingMediaPeriod(
                mediaSource.createPeriod(id, allocator, startPositionUs)!!,
                enableInitialDiscontinuity,
                periodStartUs,
                periodEndUs,
            )
        mediaPeriods.add(mediaPeriod)
        return mediaPeriod
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod?) {
        checkState(mediaPeriods.remove(mediaPeriod as ClippingMediaPeriod))
        mediaSource.releasePeriod(mediaPeriod.mediaPeriod)
        if (mediaPeriods.isEmpty() && !allowDynamicClippingUpdates) {
            refreshClippedTimeline(checkNotNull(clippingTimeline)!!.timeline)
        }
    }

    override fun releaseSourceInternal() {
        super.releaseSourceInternal()
        clippingError = null
        clippingTimeline = null
    }

    override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
        if (clippingError != null) {
            return
        }
        refreshClippedTimeline(newTimeline)
    }

    private fun refreshClippedTimeline(timeline: Timeline) {
        var windowStartUs: Long
        var windowEndUs: Long
        timeline.getWindow(/* windowIndex= */ 0, window)
        val windowPositionInPeriodUs = window.positionInFirstPeriodUs
        if ((clippingTimeline == null) || mediaPeriods.isEmpty() || allowDynamicClippingUpdates) {
            windowStartUs = startUs
            windowEndUs = endUs
            if (relativeToDefaultPosition) {
                val windowDefaultPositionUs = window.defaultPositionUs
                windowStartUs += windowDefaultPositionUs
                windowEndUs += windowDefaultPositionUs
            }
            periodStartUs = windowPositionInPeriodUs + windowStartUs
            periodEndUs =
                if (endUs == C.TIME_END_OF_SOURCE) {
                    C.TIME_END_OF_SOURCE
                } else {
                    windowPositionInPeriodUs + windowEndUs
                }
            val count = mediaPeriods.size
            for (i in 0 until count) {
                mediaPeriods[i].updateClipping(periodStartUs, periodEndUs)
            }
        } else {
            windowStartUs = periodStartUs - windowPositionInPeriodUs
            windowEndUs =
                if (endUs == C.TIME_END_OF_SOURCE) {
                    C.TIME_END_OF_SOURCE
                } else {
                    periodEndUs - windowPositionInPeriodUs
                }
        }
        try {
            clippingTimeline = ClippingTimeline(timeline, windowStartUs, windowEndUs)
        } catch (e: IllegalClippingException) {
            clippingError = e
            for (i in mediaPeriods.indices) {
                mediaPeriods[i].setClippingError(clippingError!!)
            }
            return
        }
        refreshSourceInfo(clippingTimeline!!)
    }

    private class ClippingTimeline @Throws(IllegalClippingException::class) constructor(
        timeline: Timeline,
        startUs: Long,
        endUs: Long,
    ) : ForwardingTimeline(timeline) {

        private val startUs: Long
        private val endUs: Long
        private val durationUs: Long
        private val isDynamic: Boolean

        init {
            if (timeline.periodCount != 1) {
                throw IllegalClippingException(IllegalClippingException.REASON_INVALID_PERIOD_COUNT)
            }
            val window = timeline.getWindow(0, Window())
            val resolvedStartUs = max(0L, startUs)
            if ((!window.isPlaceholder) && (resolvedStartUs != 0L) && (!window.isSeekable)) {
                throw IllegalClippingException(IllegalClippingException.REASON_NOT_SEEKABLE_TO_START)
            }
            var resolvedEndUs = if (endUs == C.TIME_END_OF_SOURCE) window.durationUs else max(0L, endUs)
            if (window.durationUs != C.TIME_UNSET) {
                if (resolvedEndUs > window.durationUs) {
                    resolvedEndUs = window.durationUs
                }
                if (resolvedStartUs > resolvedEndUs) {
                    throw IllegalClippingException(IllegalClippingException.REASON_START_EXCEEDS_END)
                }
            }
            this.startUs = resolvedStartUs
            this.endUs = resolvedEndUs
            durationUs = if (resolvedEndUs == C.TIME_UNSET) C.TIME_UNSET else resolvedEndUs - resolvedStartUs
            isDynamic =
                window.isDynamic &&
                    ((resolvedEndUs == C.TIME_UNSET) ||
                        ((window.durationUs != C.TIME_UNSET) && (resolvedEndUs == window.durationUs)))
        }

        override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
            timeline.getWindow(/* windowIndex= */ 0, window, /* defaultPositionProjectionUs= */ 0)
            window.positionInFirstPeriodUs += startUs
            window.durationUs = durationUs
            window.isDynamic = isDynamic
            if (window.defaultPositionUs != C.TIME_UNSET) {
                window.defaultPositionUs = max(window.defaultPositionUs, startUs)
                window.defaultPositionUs =
                    if (endUs == C.TIME_UNSET) window.defaultPositionUs else min(window.defaultPositionUs, endUs)
                window.defaultPositionUs -= startUs
            }
            val startMs = Util.usToMs(startUs)
            if (window.presentationStartTimeMs != C.TIME_UNSET) {
                window.presentationStartTimeMs += startMs
            }
            if (window.windowStartTimeMs != C.TIME_UNSET) {
                window.windowStartTimeMs += startMs
            }
            return window
        }

        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
            timeline.getPeriod(/* periodIndex= */ 0, period, setIds)
            val positionInClippedWindowUs = period.positionInWindowUs - startUs
            val periodDurationUs =
                if (durationUs == C.TIME_UNSET) C.TIME_UNSET else durationUs - positionInClippedWindowUs
            return period.set(
                period.id, period.uid, /* windowIndex= */ 0, periodDurationUs, positionInClippedWindowUs,
            )
        }
    }
}
