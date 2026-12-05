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

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.IntDef
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.source.CompositeMediaSource
import com.google.android.exoplayer2.source.LoadEventInfo
import com.google.android.exoplayer2.source.MaskingMediaPeriod
import com.google.android.exoplayer2.source.MediaPeriod
import com.google.android.exoplayer2.source.MediaSource
import com.google.android.exoplayer2.ui.AdViewProvider
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.Util
import java.io.IOException
import java.lang.annotation.Documented
import java.lang.annotation.Retention
import java.lang.annotation.RetentionPolicy
import java.util.ArrayList
import java.util.Arrays

/**
 * A [MediaSource] that inserts ads linearly into a provided content media source.
 *
 * <p>The wrapped content media source must contain a single [Timeline.Period].
 */
class AdsMediaSource(
    private val contentMediaSource: MediaSource,
    private val adTagDataSpec: DataSpec,
    private val adsId: Any,
    private val adMediaSourceFactory: MediaSource.Factory,
    private val adsLoader: AdsLoader,
    private val adViewProvider: AdViewProvider,
) : CompositeMediaSource<MediaSource.MediaPeriodId>() {

    /**
     * Wrapper for exceptions that occur while loading ads.
     */
    class AdLoadException private constructor(
        @Type @JvmField val type: Int,
        cause: Exception?,
    ) : IOException(cause) {

        @Documented
        @Retention(RetentionPolicy.SOURCE)
        @Target(AnnotationTarget.TYPE, AnnotationTarget.PROPERTY, AnnotationTarget.VALUE_PARAMETER)
        @IntDef(TYPE_AD, TYPE_AD_GROUP, TYPE_ALL_ADS, TYPE_UNEXPECTED)
        annotation class Type

        fun getRuntimeExceptionForUnexpected(): RuntimeException {
            checkState(type == TYPE_UNEXPECTED)
            return checkNotNull(cause) as RuntimeException
        }

        companion object {
            const val TYPE_AD: Int = 0
            const val TYPE_AD_GROUP: Int = 1
            const val TYPE_ALL_ADS: Int = 2
            const val TYPE_UNEXPECTED: Int = 3

            @JvmStatic
            fun createForAd(error: Exception): AdLoadException {
                return AdLoadException(TYPE_AD, error)
            }

            @JvmStatic
            fun createForAdGroup(error: Exception, adGroupIndex: Int): AdLoadException {
                return AdLoadException(
                    TYPE_AD_GROUP, IOException("Failed to load ad group $adGroupIndex", error),
                )
            }

            @JvmStatic
            fun createForAllAds(error: Exception): AdLoadException {
                return AdLoadException(TYPE_ALL_ADS, error)
            }

            @JvmStatic
            fun createForUnexpected(error: RuntimeException): AdLoadException {
                return AdLoadException(TYPE_UNEXPECTED, error)
            }
        }
    }

    private val mainHandler: Handler = Handler(Looper.getMainLooper())
    private val period: Timeline.Period = Timeline.Period()

    private var componentListener: ComponentListener? = null
    private var contentTimeline: Timeline? = null
    private var adPlaybackState: AdPlaybackState? = null
    private var adMediaSourceHolders: Array<Array<AdMediaSourceHolder?>> = emptyArray()

    init {
        adsLoader.setSupportedContentTypes(*(adMediaSourceFactory.getSupportedTypes()!!))
    }

    override fun getMediaItem(): MediaItem {
        return contentMediaSource.getMediaItem()!!
    }

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        super.prepareSourceInternal(mediaTransferListener)
        val listener = ComponentListener()
        this.componentListener = listener
        prepareChildSource(CHILD_SOURCE_MEDIA_PERIOD_ID, contentMediaSource)
        mainHandler.post {
            adsLoader.start(
                /* adsMediaSource= */ this,
                adTagDataSpec,
                adsId,
                adViewProvider,
                listener,
            )
        }
    }

    override fun createPeriod(
        id: MediaSource.MediaPeriodId?,
        allocator: Allocator?,
        startPositionUs: Long,
    ): MediaPeriod {
        val validId = id!!
        val validAllocator = allocator!!
        val playbackState = adPlaybackState!!
        if (playbackState.adGroupCount > 0 && validId.isAd) {
            val adGroupIndex = validId.adGroupIndex
            val adIndexInAdGroup = validId.adIndexInAdGroup
            if (adMediaSourceHolders[adGroupIndex].size <= adIndexInAdGroup) {
                val adCount = adIndexInAdGroup + 1
                adMediaSourceHolders[adGroupIndex] =
                    Arrays.copyOf(adMediaSourceHolders[adGroupIndex], adCount)
            }
            var adMediaSourceHolder = adMediaSourceHolders[adGroupIndex][adIndexInAdGroup]
            if (adMediaSourceHolder == null) {
                adMediaSourceHolder = AdMediaSourceHolder(validId)
                adMediaSourceHolders[adGroupIndex][adIndexInAdGroup] = adMediaSourceHolder
                maybeUpdateAdMediaSources()
            }
            return adMediaSourceHolder.createMediaPeriod(validId, validAllocator, startPositionUs)
        } else {
            val mediaPeriod = MaskingMediaPeriod(validId, validAllocator, startPositionUs)
            mediaPeriod.setMediaSource(contentMediaSource)
            mediaPeriod.createPeriod(validId)
            return mediaPeriod
        }
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod?) {
        val maskingMediaPeriod = mediaPeriod as MaskingMediaPeriod
        val id = maskingMediaPeriod.id
        if (id.isAd) {
            val adMediaSourceHolder =
                checkNotNull(adMediaSourceHolders[id.adGroupIndex][id.adIndexInAdGroup])!!
            adMediaSourceHolder.releaseMediaPeriod(maskingMediaPeriod)
            if (adMediaSourceHolder.isInactive) {
                adMediaSourceHolder.release()
                adMediaSourceHolders[id.adGroupIndex][id.adIndexInAdGroup] = null
            }
        } else {
            maskingMediaPeriod.releasePeriod()
        }
    }

    override fun releaseSourceInternal() {
        super.releaseSourceInternal()
        val listener = componentListener!!
        this.componentListener = null
        listener.stop()
        contentTimeline = null
        adPlaybackState = null
        adMediaSourceHolders = emptyArray()
        mainHandler.post { adsLoader.stop(/* adsMediaSource= */ this, listener) }
    }

    override fun onChildSourceInfoRefreshed(
        childSourceId: MediaSource.MediaPeriodId,
        mediaSource: MediaSource,
        newTimeline: Timeline,
    ) {
        if (childSourceId.isAd) {
            val adGroupIndex = childSourceId.adGroupIndex
            val adIndexInAdGroup = childSourceId.adIndexInAdGroup
            checkNotNull(adMediaSourceHolders[adGroupIndex][adIndexInAdGroup])!!
                .handleSourceInfoRefresh(newTimeline)
        } else {
            Assertions.checkArgument(newTimeline.periodCount == 1)
            contentTimeline = newTimeline
        }
        maybeUpdateSourceInfo()
    }

    override fun getMediaPeriodIdForChildMediaPeriodId(
        childSourceId: MediaSource.MediaPeriodId,
        mediaPeriodId: MediaSource.MediaPeriodId,
    ): MediaSource.MediaPeriodId? {
        return if (childSourceId.isAd) childSourceId else mediaPeriodId
    }

    private fun onAdPlaybackState(adPlaybackState: AdPlaybackState) {
        if (this.adPlaybackState == null) {
            adMediaSourceHolders = Array(adPlaybackState.adGroupCount) { emptyArray() }
        } else {
            checkState(adPlaybackState.adGroupCount == this.adPlaybackState!!.adGroupCount)
        }
        this.adPlaybackState = adPlaybackState
        maybeUpdateAdMediaSources()
        maybeUpdateSourceInfo()
    }

    private fun maybeUpdateAdMediaSources() {
        val state = adPlaybackState ?: return
        for (adGroupIndex in adMediaSourceHolders.indices) {
            for (adIndexInAdGroup in adMediaSourceHolders[adGroupIndex].indices) {
                val adMediaSourceHolder = adMediaSourceHolders[adGroupIndex][adIndexInAdGroup]
                val adGroup = state.getAdGroup(adGroupIndex)
                if (adMediaSourceHolder != null &&
                    !adMediaSourceHolder.hasMediaSource() &&
                    adIndexInAdGroup < adGroup.uris.size
                ) {
                    val adUri = adGroup.uris[adIndexInAdGroup]
                    if (adUri != null) {
                        val adMediaItem = MediaItem.Builder().setUri(adUri)
                        val contentLocalConfiguration = contentMediaSource.getMediaItem()!!.localConfiguration
                        if (contentLocalConfiguration != null) {
                            adMediaItem.setDrmConfiguration(contentLocalConfiguration.drmConfiguration)
                        }
                        val adMediaSource = adMediaSourceFactory.createMediaSource(adMediaItem.build())!!
                        adMediaSourceHolder.initializeWithMediaSource(adMediaSource, adUri)
                    }
                }
            }
        }
    }

    private fun maybeUpdateSourceInfo() {
        val localContentTimeline = contentTimeline
        val localAdPlaybackState = adPlaybackState
        if (localAdPlaybackState != null && localContentTimeline != null) {
            if (localAdPlaybackState.adGroupCount == 0) {
                refreshSourceInfo(localContentTimeline)
            } else {
                adPlaybackState = localAdPlaybackState.withAdDurationsUs(getAdDurationsUs())
                refreshSourceInfo(SinglePeriodAdTimeline(localContentTimeline, adPlaybackState!!))
            }
        }
    }

    private fun getAdDurationsUs(): Array<LongArray> {
        val adDurationsUs = Array(adMediaSourceHolders.size) { LongArray(0) }
        for (i in adMediaSourceHolders.indices) {
            adDurationsUs[i] = LongArray(adMediaSourceHolders[i].size)
            for (j in adMediaSourceHolders[i].indices) {
                val holder = adMediaSourceHolders[i][j]
                adDurationsUs[i][j] = holder?.getDurationUs() ?: C.TIME_UNSET
            }
        }
        return adDurationsUs
    }

    private inner class ComponentListener : AdsLoader.EventListener {

        private val playerHandler: Handler = Util.createHandlerForCurrentLooper()

        @Volatile
        private var stopped: Boolean = false

        fun stop() {
            stopped = true
            playerHandler.removeCallbacksAndMessages(null)
        }

        override fun onAdPlaybackState(adPlaybackState: AdPlaybackState?) {
            if (stopped || adPlaybackState == null) {
                return
            }
            playerHandler.post {
                if (stopped) {
                    return@post
                }
                this@AdsMediaSource.onAdPlaybackState(adPlaybackState)
            }
        }

        override fun onAdLoadError(error: AdLoadException?, dataSpec: DataSpec?) {
            if (stopped || error == null || dataSpec == null) {
                return
            }
            createEventDispatcher(/* mediaPeriodId= */ null)
                .loadError(
                    LoadEventInfo(
                        LoadEventInfo.getNewId(),
                        dataSpec,
                        /* elapsedRealtimeMs= */ SystemClock.elapsedRealtime(),
                    ),
                    C.DATA_TYPE_AD,
                    error,
                    /* wasCanceled= */ true,
                )
        }
    }

    private inner class AdPrepareListener(private val adUri: Uri) : MaskingMediaPeriod.PrepareListener {

        override fun onPrepareComplete(mediaPeriodId: MediaSource.MediaPeriodId) {
            mainHandler.post {
                adsLoader.handlePrepareComplete(
                    /* adsMediaSource= */ this@AdsMediaSource,
                    mediaPeriodId.adGroupIndex,
                    mediaPeriodId.adIndexInAdGroup,
                )
            }
        }

        override fun onPrepareError(mediaPeriodId: MediaSource.MediaPeriodId, exception: IOException) {
            createEventDispatcher(mediaPeriodId)
                .loadError(
                    LoadEventInfo(
                        LoadEventInfo.getNewId(),
                        DataSpec(adUri),
                        /* elapsedRealtimeMs= */ SystemClock.elapsedRealtime(),
                    ),
                    C.DATA_TYPE_AD,
                    AdLoadException.createForAd(exception),
                    /* wasCanceled= */ true,
                )
            mainHandler.post {
                adsLoader.handlePrepareError(
                    /* adsMediaSource= */ this@AdsMediaSource,
                    mediaPeriodId.adGroupIndex,
                    mediaPeriodId.adIndexInAdGroup,
                    exception,
                )
            }
        }
    }

    private inner class AdMediaSourceHolder(private val id: MediaSource.MediaPeriodId) {

        private val activeMediaPeriods: MutableList<MaskingMediaPeriod> = ArrayList()

        private var adUri: Uri? = null
        private var adMediaSource: MediaSource? = null
        private var timeline: Timeline? = null

        fun initializeWithMediaSource(adMediaSource: MediaSource, adUri: Uri) {
            this.adMediaSource = adMediaSource
            this.adUri = adUri
            for (i in activeMediaPeriods.indices) {
                val maskingMediaPeriod = activeMediaPeriods[i]
                maskingMediaPeriod.setMediaSource(adMediaSource)
                maskingMediaPeriod.setPrepareListener(AdPrepareListener(adUri))
            }
            prepareChildSource(id, adMediaSource)
        }

        fun createMediaPeriod(
            id: MediaSource.MediaPeriodId,
            allocator: Allocator,
            startPositionUs: Long,
        ): MediaPeriod {
            val maskingMediaPeriod = MaskingMediaPeriod(id, allocator, startPositionUs)
            activeMediaPeriods.add(maskingMediaPeriod)
            if (adMediaSource != null) {
                maskingMediaPeriod.setMediaSource(adMediaSource!!)
                maskingMediaPeriod.setPrepareListener(AdPrepareListener(adUri!!))
            }
            if (timeline != null) {
                val periodUid = timeline!!.getUidOfPeriod(/* periodIndex= */ 0)
                val adSourceMediaPeriodId = MediaSource.MediaPeriodId(periodUid, id.windowSequenceNumber)
                maskingMediaPeriod.createPeriod(adSourceMediaPeriodId)
            }
            return maskingMediaPeriod
        }

        fun handleSourceInfoRefresh(timeline: Timeline) {
            Assertions.checkArgument(timeline.periodCount == 1)
            if (this.timeline == null) {
                val periodUid = timeline.getUidOfPeriod(/* periodIndex= */ 0)
                for (i in activeMediaPeriods.indices) {
                    val mediaPeriod = activeMediaPeriods[i]
                    val adSourceMediaPeriodId =
                        MediaSource.MediaPeriodId(periodUid, mediaPeriod.id.windowSequenceNumber)
                    mediaPeriod.createPeriod(adSourceMediaPeriodId)
                }
            }
            this.timeline = timeline
        }

        fun getDurationUs(): Long {
            return if (timeline == null) {
                C.TIME_UNSET
            } else {
                timeline!!.getPeriod(/* periodIndex= */ 0, period).durationUs
            }
        }

        fun releaseMediaPeriod(maskingMediaPeriod: MaskingMediaPeriod) {
            activeMediaPeriods.remove(maskingMediaPeriod)
            maskingMediaPeriod.releasePeriod()
        }

        fun release() {
            if (hasMediaSource()) {
                releaseChildSource(id)
            }
        }

        fun hasMediaSource(): Boolean {
            return adMediaSource != null
        }

        val isInactive: Boolean
            get() = activeMediaPeriods.isEmpty()
    }

    companion object {
        private val CHILD_SOURCE_MEDIA_PERIOD_ID: MediaSource.MediaPeriodId =
            MediaSource.MediaPeriodId(/* periodUid= */ Any())
    }
}
