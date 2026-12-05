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

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull

/** A [Timeline] consisting of a single period and static window. */
class SinglePeriodTimeline(
    private val presentationStartTimeMs: Long,
    private val windowStartTimeMs: Long,
    private val elapsedRealtimeEpochOffsetMs: Long,
    private val periodDurationUs: Long,
    private val windowDurationUs: Long,
    private val windowPositionInPeriodUs: Long,
    private val windowDefaultStartPositionUs: Long,
    private val isSeekable: Boolean,
    private val isDynamic: Boolean,
    private val suppressPositionProjection: Boolean,
    private val manifest: Any?,
    mediaItem: MediaItem,
    private val liveConfiguration: MediaItem.LiveConfiguration?,
) : Timeline() {

    private val mediaItem: MediaItem = checkNotNull(mediaItem)!!

    @Deprecated("Use SinglePeriodTimeline(long, boolean, boolean, boolean, Object, MediaItem) instead.")
    @Suppress("DEPRECATION")
    constructor(
        durationUs: Long,
        isSeekable: Boolean,
        isDynamic: Boolean,
        isLive: Boolean,
        manifest: Any?,
        tag: Any?,
    ) : this(
        durationUs,
        durationUs,
        /* windowPositionInPeriodUs= */ 0,
        /* windowDefaultStartPositionUs= */ 0,
        isSeekable,
        isDynamic,
        isLive,
        manifest,
        tag,
    )

    constructor(
        durationUs: Long,
        isSeekable: Boolean,
        isDynamic: Boolean,
        useLiveConfiguration: Boolean,
        manifest: Any?,
        mediaItem: MediaItem,
    ) : this(
        durationUs,
        durationUs,
        /* windowPositionInPeriodUs= */ 0,
        /* windowDefaultStartPositionUs= */ 0,
        isSeekable,
        isDynamic,
        useLiveConfiguration,
        manifest,
        mediaItem,
    )

    @Deprecated("Use SinglePeriodTimeline(long, long, long, long, boolean, boolean, boolean, Object, MediaItem) instead.")
    @Suppress("DEPRECATION")
    constructor(
        periodDurationUs: Long,
        windowDurationUs: Long,
        windowPositionInPeriodUs: Long,
        windowDefaultStartPositionUs: Long,
        isSeekable: Boolean,
        isDynamic: Boolean,
        isLive: Boolean,
        manifest: Any?,
        tag: Any?,
    ) : this(
        /* presentationStartTimeMs= */ C.TIME_UNSET,
        /* windowStartTimeMs= */ C.TIME_UNSET,
        /* elapsedRealtimeEpochOffsetMs= */ C.TIME_UNSET,
        periodDurationUs,
        windowDurationUs,
        windowPositionInPeriodUs,
        windowDefaultStartPositionUs,
        isSeekable,
        isDynamic,
        isLive,
        manifest,
        tag,
    )

    constructor(
        periodDurationUs: Long,
        windowDurationUs: Long,
        windowPositionInPeriodUs: Long,
        windowDefaultStartPositionUs: Long,
        isSeekable: Boolean,
        isDynamic: Boolean,
        useLiveConfiguration: Boolean,
        manifest: Any?,
        mediaItem: MediaItem,
    ) : this(
        /* presentationStartTimeMs= */ C.TIME_UNSET,
        /* windowStartTimeMs= */ C.TIME_UNSET,
        /* elapsedRealtimeEpochOffsetMs= */ C.TIME_UNSET,
        periodDurationUs,
        windowDurationUs,
        windowPositionInPeriodUs,
        windowDefaultStartPositionUs,
        isSeekable,
        isDynamic,
        /* suppressPositionProjection= */ false,
        manifest,
        mediaItem,
        if (useLiveConfiguration) mediaItem.liveConfiguration else null,
    )

    @Deprecated("Use SinglePeriodTimeline(...) instead.")
    @Suppress("DEPRECATION")
    constructor(
        presentationStartTimeMs: Long,
        windowStartTimeMs: Long,
        elapsedRealtimeEpochOffsetMs: Long,
        periodDurationUs: Long,
        windowDurationUs: Long,
        windowPositionInPeriodUs: Long,
        windowDefaultStartPositionUs: Long,
        isSeekable: Boolean,
        isDynamic: Boolean,
        isLive: Boolean,
        manifest: Any?,
        tag: Any?,
    ) : this(
        presentationStartTimeMs,
        windowStartTimeMs,
        elapsedRealtimeEpochOffsetMs,
        periodDurationUs,
        windowDurationUs,
        windowPositionInPeriodUs,
        windowDefaultStartPositionUs,
        isSeekable,
        isDynamic,
        /* suppressPositionProjection= */ false,
        manifest,
        MEDIA_ITEM.buildUpon().setTag(tag).build(),
        if (isLive) MEDIA_ITEM.liveConfiguration else null,
    )

    @Deprecated("Use SinglePeriodTimeline(...) instead.")
    @Suppress("DEPRECATION")
    constructor(
        presentationStartTimeMs: Long,
        windowStartTimeMs: Long,
        elapsedRealtimeEpochOffsetMs: Long,
        periodDurationUs: Long,
        windowDurationUs: Long,
        windowPositionInPeriodUs: Long,
        windowDefaultStartPositionUs: Long,
        isSeekable: Boolean,
        isDynamic: Boolean,
        manifest: Any?,
        mediaItem: MediaItem,
        liveConfiguration: MediaItem.LiveConfiguration?,
    ) : this(
        presentationStartTimeMs,
        windowStartTimeMs,
        elapsedRealtimeEpochOffsetMs,
        periodDurationUs,
        windowDurationUs,
        windowPositionInPeriodUs,
        windowDefaultStartPositionUs,
        isSeekable,
        isDynamic,
        /* suppressPositionProjection= */ false,
        manifest,
        mediaItem,
        liveConfiguration,
    )

    override val windowCount: Int
        get() = 1

    override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
        Assertions.checkIndex(windowIndex, 0, 1)
        var windowDefaultStartPositionUs = this.windowDefaultStartPositionUs
        if ((isDynamic && (!suppressPositionProjection)) && (defaultPositionProjectionUs != 0L)) {
            if (windowDurationUs == C.TIME_UNSET) {
                windowDefaultStartPositionUs = C.TIME_UNSET
            } else {
                windowDefaultStartPositionUs += defaultPositionProjectionUs
                if (windowDefaultStartPositionUs > windowDurationUs) {
                    windowDefaultStartPositionUs = C.TIME_UNSET
                }
            }
        }
        return window.set(
            Window.SINGLE_WINDOW_UID,
            mediaItem,
            manifest,
            presentationStartTimeMs,
            windowStartTimeMs,
            elapsedRealtimeEpochOffsetMs,
            isSeekable,
            isDynamic,
            liveConfiguration,
            windowDefaultStartPositionUs,
            windowDurationUs,
            /* firstPeriodIndex= */ 0,
            /* lastPeriodIndex= */ 0,
            windowPositionInPeriodUs,
        )
    }

    override val periodCount: Int
        get() = 1

    override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
        Assertions.checkIndex(periodIndex, 0, 1)
        val uid = if (setIds) UID else null
        return period.set(/* id= */ null, uid, 0, periodDurationUs, -windowPositionInPeriodUs)
    }

    override fun getIndexOfPeriod(uid: Any?): Int {
        return if (UID == uid) 0 else C.INDEX_UNSET
    }

    override fun getUidOfPeriod(periodIndex: Int): Any {
        Assertions.checkIndex(periodIndex, 0, 1)
        return UID
    }

    companion object {
        private val UID = Any()
        private val MEDIA_ITEM =
            MediaItem.Builder().setMediaId("SinglePeriodTimeline").setUri(Uri.EMPTY).build()
    }
}
