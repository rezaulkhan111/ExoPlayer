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

import android.os.Looper
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.analytics.PlayerId
import com.google.android.exoplayer2.drm.DefaultDrmSessionManagerProvider
import com.google.android.exoplayer2.drm.DrmSessionManager
import com.google.android.exoplayer2.drm.DrmSessionManagerProvider
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory
import com.google.android.exoplayer2.extractor.ExtractorsFactory
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DefaultLoadErrorHandlingPolicy
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.errorprone.annotations.CanIgnoreReturnValue

/**
 * Provides one period that loads data from a [Uri][android.net.Uri] and extracted using an [Extractor][com.google.android.exoplayer2.extractor.Extractor].
 */
class ProgressiveMediaSource private constructor(
    private val mediaItem: MediaItem,
    private val dataSourceFactory: DataSource.Factory,
    private val progressiveMediaExtractorFactory: ProgressiveMediaExtractor.Factory,
    private val drmSessionManager: DrmSessionManager,
    private val loadableLoadErrorHandlingPolicy: LoadErrorHandlingPolicy,
    private val continueLoadingCheckIntervalBytes: Int,
) : BaseMediaSource(), ProgressiveMediaPeriod.Listener {

    /** Factory for [ProgressiveMediaSource]s. */
    @Suppress("DEPRECATION")
    class Factory @JvmOverloads constructor(
        private val dataSourceFactory: DataSource.Factory,
        private var progressiveMediaExtractorFactory: ProgressiveMediaExtractor.Factory =
            object : ProgressiveMediaExtractor.Factory {
                override fun createProgressiveMediaExtractor(playerId: PlayerId?): ProgressiveMediaExtractor {
                    return BundledExtractorsAdapter(DefaultExtractorsFactory())
                }
            },
    ) : MediaSourceFactory {

        private var drmSessionManagerProvider: DrmSessionManagerProvider = DefaultDrmSessionManagerProvider()
        private var loadErrorHandlingPolicy: LoadErrorHandlingPolicy = DefaultLoadErrorHandlingPolicy()
        private var continueLoadingCheckIntervalBytes: Int = DEFAULT_LOADING_CHECK_INTERVAL_BYTES
        private var customCacheKey: String? = null
        private var tag: Any? = null

        constructor(
            dataSourceFactory: DataSource.Factory,
            extractorsFactory: ExtractorsFactory,
        ) : this(
            dataSourceFactory,
            object : ProgressiveMediaExtractor.Factory {
                override fun createProgressiveMediaExtractor(playerId: PlayerId?): ProgressiveMediaExtractor {
                    return BundledExtractorsAdapter(extractorsFactory)
                }
            },
        )

        constructor(
            dataSourceFactory: DataSource.Factory,
            progressiveMediaExtractorFactory: ProgressiveMediaExtractor.Factory,
            drmSessionManagerProvider: DrmSessionManagerProvider,
            loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
            continueLoadingCheckIntervalBytes: Int,
        ) : this(dataSourceFactory, progressiveMediaExtractorFactory) {
            this.drmSessionManagerProvider = drmSessionManagerProvider
            this.loadErrorHandlingPolicy = loadErrorHandlingPolicy
            this.continueLoadingCheckIntervalBytes = continueLoadingCheckIntervalBytes
        }

        @CanIgnoreReturnValue
        override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy?): Factory {
            this.loadErrorHandlingPolicy =
                checkNotNull(
                    loadErrorHandlingPolicy,
                    "MediaSource.Factory#setLoadErrorHandlingPolicy no longer handles null by instantiating a new DefaultLoadErrorHandlingPolicy. Explicitly construct and pass an instance in order to retain the old behavior.",
                )!!
            return this
        }

        @CanIgnoreReturnValue
        fun setContinueLoadingCheckIntervalBytes(continueLoadingCheckIntervalBytes: Int): Factory {
            this.continueLoadingCheckIntervalBytes = continueLoadingCheckIntervalBytes
            return this
        }

        @CanIgnoreReturnValue
        override fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider?): Factory {
            this.drmSessionManagerProvider =
                checkNotNull(
                    drmSessionManagerProvider,
                    "MediaSource.Factory#setDrmSessionManagerProvider no longer handles null by instantiating a new DefaultDrmSessionManagerProvider. Explicitly construct and pass an instance in order to retain the old behavior.",
                )!!
            return this
        }

        override fun createMediaSource(mediaItem: MediaItem?): ProgressiveMediaSource {
            var item = checkNotNull(mediaItem)!!
            checkNotNull(item.localConfiguration)
            val needsTag = (item.localConfiguration!!.tag == null) && (tag != null)
            val needsCustomCacheKey =
                (item.localConfiguration!!.customCacheKey == null) && (customCacheKey != null)
            if (needsTag && needsCustomCacheKey) {
                item = item.buildUpon().setTag(tag).setCustomCacheKey(customCacheKey).build()
            } else if (needsTag) {
                item = item.buildUpon().setTag(tag).build()
            } else if (needsCustomCacheKey) {
                item = item.buildUpon().setCustomCacheKey(customCacheKey).build()
            }
            return ProgressiveMediaSource(
                item,
                dataSourceFactory,
                progressiveMediaExtractorFactory,
                checkNotNull(drmSessionManagerProvider.get(item))!!,
                loadErrorHandlingPolicy,
                continueLoadingCheckIntervalBytes,
            )
        }

        @C.ContentType
        override fun getSupportedTypes(): IntArray {
            return intArrayOf(C.CONTENT_TYPE_OTHER)
        }
    }

    private val localConfiguration: MediaItem.LocalConfiguration = checkNotNull(mediaItem.localConfiguration)!!

    private var timelineIsPlaceholder: Boolean = true
    private var timelineDurationUs: Long = C.TIME_UNSET
    private var timelineIsSeekable: Boolean = false
    private var timelineIsLive: Boolean = false
    private var transferListener: TransferListener? = null

    override fun getMediaItem(): MediaItem {
        return mediaItem
    }

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        transferListener = mediaTransferListener
        drmSessionManager.prepare()
        drmSessionManager.setPlayer(
            /* playbackLooper= */ checkNotNull(Looper.myLooper())!!, getPlayerId(),
        )
        notifySourceInfoRefreshed()
    }

    override fun maybeThrowSourceInfoRefreshError() {}

    override fun createPeriod(id: MediaSource.MediaPeriodId?, allocator: Allocator?, startPositionUs: Long): MediaPeriod {
        val dataSource = dataSourceFactory.createDataSource()!!
        if (transferListener != null) {
            dataSource.addTransferListener(transferListener)
        }
        return ProgressiveMediaPeriod(
            localConfiguration.uri,
            dataSource,
            checkNotNull(progressiveMediaExtractorFactory.createProgressiveMediaExtractor(getPlayerId()))!!,
            drmSessionManager,
            createDrmEventDispatcher(id),
            loadableLoadErrorHandlingPolicy,
            createEventDispatcher(id),
            this,
            checkNotNull(allocator)!!,
            localConfiguration.customCacheKey,
            continueLoadingCheckIntervalBytes,
        )
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod?) {
        (mediaPeriod as ProgressiveMediaPeriod).release()
    }

    override fun releaseSourceInternal() {
        drmSessionManager.release()
    }

    override fun onSourceInfoRefreshed(durationUs: Long, isSeekable: Boolean, isLive: Boolean) {
        val validDurationUs = if (durationUs == C.TIME_UNSET) timelineDurationUs else durationUs
        if ((!timelineIsPlaceholder) &&
            (timelineDurationUs == validDurationUs) &&
            (timelineIsSeekable == isSeekable) &&
            (timelineIsLive == isLive)
        ) {
            return
        }
        timelineDurationUs = validDurationUs
        timelineIsSeekable = isSeekable
        timelineIsLive = isLive
        timelineIsPlaceholder = false
        notifySourceInfoRefreshed()
    }

    private fun notifySourceInfoRefreshed() {
        var timeline: Timeline =
            SinglePeriodTimeline(
                timelineDurationUs,
                timelineIsSeekable,
                /* isDynamic= */ false,
                /* useLiveConfiguration= */ timelineIsLive,
                /* manifest= */ null,
                mediaItem,
            )
        if (timelineIsPlaceholder) {
            timeline =
                object : ForwardingTimeline(timeline) {
                    override fun getWindow(
                        windowIndex: Int,
                        window: Window,
                        defaultPositionProjectionUs: Long,
                    ): Window {
                        super.getWindow(windowIndex, window, defaultPositionProjectionUs)
                        window.isPlaceholder = true
                        return window
                    }

                    override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
                        super.getPeriod(periodIndex, period, setIds)
                        period.isPlaceholder = true
                        return period
                    }
                }
        }
        refreshSourceInfo(timeline)
    }

    companion object {
        /** The default number of bytes that should be loaded between each invocation. */
        const val DEFAULT_LOADING_CHECK_INTERVAL_BYTES: Int = 1024 * 1024
    }
}
