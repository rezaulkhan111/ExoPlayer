/*
 * Copyright (C) 2019 The Android Open Source Project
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

import android.util.Pair
import androidx.annotation.VisibleForTesting
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.source.ads.AdPlaybackState
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Util

/**
 * A [MediaSource] that masks the [Timeline] with a placeholder until the actual media
 * structure is known.
 */
class MaskingMediaSource(
    mediaSource: MediaSource,
    useLazyPreparation: Boolean,
) : WrappingMediaSource(mediaSource) {

    private val useLazyPreparation: Boolean = useLazyPreparation && mediaSource.isSingleWindow()
    private val window: Timeline.Window = Timeline.Window()
    private val period: Timeline.Period = Timeline.Period()

    private var maskingTimeline: MaskingTimeline

    /** Returns the [Timeline]. */
    val timeline: Timeline
        get() = maskingTimeline

    private var unpreparedMaskingMediaPeriod: MaskingMediaPeriod? = null
    private var hasStartedPreparing: Boolean = false
    private var isPrepared: Boolean = false
    private var hasRealTimeline: Boolean = false

    init {
        val initialTimeline = mediaSource.getInitialTimeline()
        if (initialTimeline != null) {
            maskingTimeline =
                MaskingTimeline.createWithRealTimeline(
                    initialTimeline, /* firstWindowUid= */ null, /* firstPeriodUid= */ null,
                )
            hasRealTimeline = true
        } else {
            maskingTimeline = MaskingTimeline.createWithPlaceholderTimeline(mediaSource.getMediaItem()!!)
        }
    }

    override fun prepareSourceInternal() {
        if (!useLazyPreparation) {
            hasStartedPreparing = true
            prepareChildSource()
        }
    }

    @Suppress("MissingSuperCall")
    override fun maybeThrowSourceInfoRefreshError() {
        // Do nothing. Source info refresh errors will be thrown when calling
        // MaskingMediaPeriod.maybeThrowPrepareError.
    }

    override fun createPeriod(
        id: MediaSource.MediaPeriodId?,
        allocator: Allocator?,
        startPositionUs: Long,
    ): MaskingMediaPeriod {
        val validId = checkNotNull(id)!!
        val mediaPeriod = MaskingMediaPeriod(validId, checkNotNull(allocator)!!, startPositionUs)
        mediaPeriod.setMediaSource(mediaSource)
        if (isPrepared) {
            val idInSource = validId.copyWithPeriodUid(getInternalPeriodUid(validId.periodUid))
            mediaPeriod.createPeriod(idInSource)
        } else {
            unpreparedMaskingMediaPeriod = mediaPeriod
            if (!hasStartedPreparing) {
                hasStartedPreparing = true
                prepareChildSource()
            }
        }
        return mediaPeriod
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod?) {
        (mediaPeriod as MaskingMediaPeriod).releasePeriod()
        if (mediaPeriod === unpreparedMaskingMediaPeriod) {
            unpreparedMaskingMediaPeriod = null
        }
    }

    override fun releaseSourceInternal() {
        isPrepared = false
        hasStartedPreparing = false
        super.releaseSourceInternal()
    }

    override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
        var idForMaskingPeriodPreparation: MediaSource.MediaPeriodId? = null
        if (isPrepared) {
            maskingTimeline = maskingTimeline.cloneWithUpdatedTimeline(newTimeline)
            val unpreparedPeriod = unpreparedMaskingMediaPeriod
            if (unpreparedPeriod != null) {
                setPreparePositionOverrideToUnpreparedMaskingPeriod(
                    unpreparedPeriod.preparePositionOverrideUs,
                )
            }
        } else if (newTimeline.isEmpty) {
            maskingTimeline =
                if (hasRealTimeline) {
                    maskingTimeline.cloneWithUpdatedTimeline(newTimeline)
                } else {
                    MaskingTimeline.createWithRealTimeline(
                        newTimeline,
                        Timeline.Window.SINGLE_WINDOW_UID,
                        MaskingTimeline.MASKING_EXTERNAL_PERIOD_UID,
                    )
                }
        } else {
            newTimeline.getWindow(/* windowIndex= */ 0, window)
            var windowStartPositionUs = window.defaultPositionUs
            val windowUid = window.uid
            val unpreparedPeriod = unpreparedMaskingMediaPeriod
            if (unpreparedPeriod != null) {
                val periodPreparePositionUs = unpreparedPeriod.preparePositionUs
                maskingTimeline.getPeriodByUid(unpreparedPeriod.id.periodUid, period)
                val windowPreparePositionUs = period.positionInWindowUs + periodPreparePositionUs
                val oldWindowDefaultPositionUs =
                    maskingTimeline.getWindow(/* windowIndex= */ 0, window).defaultPositionUs
                if (windowPreparePositionUs != oldWindowDefaultPositionUs) {
                    windowStartPositionUs = windowPreparePositionUs
                }
            }
            val periodUidAndPositionUs: Pair<Any, Long> =
                checkNotNull(
                    newTimeline.getPeriodPositionUs(
                        window, period, /* windowIndex= */ 0, windowStartPositionUs,
                    ),
                )!!
            val periodUid = periodUidAndPositionUs.first
            val periodPositionUs = periodUidAndPositionUs.second
            maskingTimeline =
                if (hasRealTimeline) {
                    maskingTimeline.cloneWithUpdatedTimeline(newTimeline)
                } else {
                    MaskingTimeline.createWithRealTimeline(newTimeline, windowUid, periodUid)
                }
            if (unpreparedPeriod != null) {
                setPreparePositionOverrideToUnpreparedMaskingPeriod(periodPositionUs)
                idForMaskingPeriodPreparation =
                    unpreparedPeriod.id.copyWithPeriodUid(getInternalPeriodUid(unpreparedPeriod.id.periodUid))
            }
        }
        hasRealTimeline = true
        isPrepared = true
        refreshSourceInfo(this.maskingTimeline)
        if (idForMaskingPeriodPreparation != null) {
            checkNotNull(unpreparedMaskingMediaPeriod)!!
                .createPeriod(idForMaskingPeriodPreparation)
        }
    }

    override fun getMediaPeriodIdForChildMediaPeriodId(mediaPeriodId: MediaSource.MediaPeriodId): MediaSource.MediaPeriodId {
        return mediaPeriodId.copyWithPeriodUid(getExternalPeriodUid(mediaPeriodId.periodUid))
    }

    private fun getInternalPeriodUid(externalPeriodUid: Any): Any {
        return if ((maskingTimeline.replacedInternalPeriodUid != null) && (externalPeriodUid == MaskingTimeline.MASKING_EXTERNAL_PERIOD_UID)) {
            maskingTimeline.replacedInternalPeriodUid!!
        } else {
            externalPeriodUid
        }
    }

    private fun getExternalPeriodUid(internalPeriodUid: Any): Any {
        return if ((maskingTimeline.replacedInternalPeriodUid != null) && (maskingTimeline.replacedInternalPeriodUid == internalPeriodUid)) {
            MaskingTimeline.MASKING_EXTERNAL_PERIOD_UID
        } else {
            internalPeriodUid
        }
    }

    private fun setPreparePositionOverrideToUnpreparedMaskingPeriod(preparePositionOverrideUs: Long) {
        var overrideUs = preparePositionOverrideUs
        val maskingPeriod = checkNotNull(unpreparedMaskingMediaPeriod)!!
        val maskingPeriodIndex = maskingTimeline.getIndexOfPeriod(maskingPeriod.id.periodUid)
        if (maskingPeriodIndex == C.INDEX_UNSET) {
            return
        }
        val periodDurationUs = maskingTimeline.getPeriod(maskingPeriodIndex, period).durationUs
        if (periodDurationUs != C.TIME_UNSET) {
            if (overrideUs >= periodDurationUs) {
                overrideUs = kotlin.math.max(0L, periodDurationUs - 1)
            }
        }
        maskingPeriod.overridePreparePositionUs(overrideUs)
    }

    /**
     * Timeline used as placeholder for an unprepared media source. After preparation, a
     * MaskingTimeline is used to keep the originally assigned masking period ID.
     */
    internal class MaskingTimeline private constructor(
        timeline: Timeline,
        val replacedInternalWindowUid: Any?,
        val replacedInternalPeriodUid: Any?,
    ) : ForwardingTimeline(timeline) {

        /**
         * Returns a copy with an updated timeline. This keeps the existing period replacement.
         *
         * @param timeline The new timeline.
         */
        fun cloneWithUpdatedTimeline(timeline: Timeline): MaskingTimeline {
            return MaskingTimeline(timeline, replacedInternalWindowUid, replacedInternalPeriodUid)
        }

        override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
            timeline.getWindow(windowIndex, window, defaultPositionProjectionUs)
            if (Util.areEqual(window.uid, replacedInternalWindowUid)) {
                window.uid = Window.SINGLE_WINDOW_UID
            }
            return window
        }

        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
            timeline.getPeriod(periodIndex, period, setIds)
            if (Util.areEqual(period.uid, replacedInternalPeriodUid) && setIds) {
                period.uid = MASKING_EXTERNAL_PERIOD_UID
            }
            return period
        }

        override fun getIndexOfPeriod(uid: Any?): Int {
            return timeline.getIndexOfPeriod(
                if ((MASKING_EXTERNAL_PERIOD_UID == uid) && (replacedInternalPeriodUid != null)) {
                    replacedInternalPeriodUid
                } else {
                    uid
                },
            )
        }

        override fun getUidOfPeriod(periodIndex: Int): Any {
            val uid = timeline.getUidOfPeriod(periodIndex)
            return if (Util.areEqual(uid, replacedInternalPeriodUid)) MASKING_EXTERNAL_PERIOD_UID else uid!!
        }

        companion object {
            @JvmField
            val MASKING_EXTERNAL_PERIOD_UID: Any = Any()

            /** Returns an instance with a placeholder timeline using the provided [MediaItem]. */
            fun createWithPlaceholderTimeline(mediaItem: MediaItem): MaskingTimeline {
                return MaskingTimeline(
                    PlaceholderTimeline(mediaItem),
                    Window.SINGLE_WINDOW_UID,
                    MASKING_EXTERNAL_PERIOD_UID,
                )
            }

            /**
             * Returns an instance with a real timeline, replacing the provided period ID with the already
             * assigned masking period ID.
             */
            fun createWithRealTimeline(
                timeline: Timeline,
                firstWindowUid: Any?,
                firstPeriodUid: Any?,
            ): MaskingTimeline {
                return MaskingTimeline(timeline, firstWindowUid, firstPeriodUid)
            }
        }
    }

    /** A timeline with one dynamic window with a period of indeterminate duration. */
    @VisibleForTesting
    class PlaceholderTimeline(private val mediaItem: MediaItem) : Timeline() {

        override val windowCount: Int
            get() = 1

        override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
            window.set(
                Window.SINGLE_WINDOW_UID,
                mediaItem,
                /* manifest= */ null,
                /* presentationStartTimeMs= */ C.TIME_UNSET,
                /* windowStartTimeMs= */ C.TIME_UNSET,
                /* elapsedRealtimeEpochOffsetMs= */ C.TIME_UNSET,
                /* isSeekable= */ false,
                /* isDynamic= */ true,
                /* liveConfiguration= */ null,
                /* defaultPositionUs= */ 0,
                /* durationUs= */ C.TIME_UNSET,
                /* firstPeriodIndex= */ 0,
                /* lastPeriodIndex= */ 0,
                /* positionInFirstPeriodUs= */ 0,
            )
            window.isPlaceholder = true
            return window
        }

        override val periodCount: Int
            get() = 1

        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
            period.set(
                /* id= */ if (setIds) 0 else null,
                /* uid= */ if (setIds) MaskingTimeline.MASKING_EXTERNAL_PERIOD_UID else null,
                /* windowIndex= */ 0,
                /* durationUs = */ C.TIME_UNSET,
                /* positionInWindowUs= */ 0,
                /* adPlaybackState= */ AdPlaybackState.NONE,
                /* isPlaceholder= */ true,
            )
            return period
        }

        override fun getIndexOfPeriod(uid: Any?): Int {
            return if (uid == MaskingTimeline.MASKING_EXTERNAL_PERIOD_UID) 0 else C.INDEX_UNSET
        }

        override fun getUidOfPeriod(periodIndex: Int): Any {
            return MaskingTimeline.MASKING_EXTERNAL_PERIOD_UID
        }
    }
}
