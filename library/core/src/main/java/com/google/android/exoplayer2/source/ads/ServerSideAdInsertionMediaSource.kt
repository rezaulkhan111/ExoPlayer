/*
 * Copyright 2021 The Android Open Source Project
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

import android.os.Handler
import android.util.Pair
import androidx.annotation.GuardedBy
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.FormatHolder
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.SeekParameters
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.decoder.DecoderInputBuffer
import com.google.android.exoplayer2.drm.DrmSession
import com.google.android.exoplayer2.drm.DrmSessionEventListener
import com.google.android.exoplayer2.offline.StreamKey
import com.google.android.exoplayer2.source.BaseMediaSource
import com.google.android.exoplayer2.source.EmptySampleStream
import com.google.android.exoplayer2.source.ForwardingTimeline
import com.google.android.exoplayer2.source.LoadEventInfo
import com.google.android.exoplayer2.source.MediaLoadData
import com.google.android.exoplayer2.source.MediaPeriod
import com.google.android.exoplayer2.source.MediaSource
import com.google.android.exoplayer2.source.MediaSourceEventListener
import com.google.android.exoplayer2.source.SampleStream
import com.google.android.exoplayer2.source.TrackGroupArray
import com.google.android.exoplayer2.source.ads.ServerSideAdInsertionUtil.getAdCountInGroup
import com.google.android.exoplayer2.source.ads.ServerSideAdInsertionUtil.getMediaPeriodPositionUs
import com.google.android.exoplayer2.source.ads.ServerSideAdInsertionUtil.getMediaPeriodPositionUsForAd
import com.google.android.exoplayer2.source.ads.ServerSideAdInsertionUtil.getMediaPeriodPositionUsForContent
import com.google.android.exoplayer2.source.ads.ServerSideAdInsertionUtil.getStreamPositionUs
import com.google.android.exoplayer2.trackselection.ExoTrackSelection
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.Util
import com.google.common.collect.ArrayListMultimap
import com.google.common.collect.ImmutableMap
import com.google.common.collect.Iterables
import com.google.common.collect.ListMultimap
import java.io.IOException
import java.util.ArrayList
import java.util.Arrays
import java.util.HashMap

/**
 * A [MediaSource] for server-side inserted ad breaks.
 *
 * <p>The media source publishes a [Timeline] for the wrapped [MediaSource] with the
 * server-side inserted ad breaks and ensures that playback continues seamlessly with the wrapped
 * media across all transitions.
 *
 * <p>The ad breaks need to be specified using [setAdPlaybackStates] and can be updated
 * during playback.
 */
class ServerSideAdInsertionMediaSource(
    private val mediaSource: MediaSource,
    private val adPlaybackStateUpdater: AdPlaybackStateUpdater? = null,
) : BaseMediaSource(),
    MediaSource.MediaSourceCaller,
    MediaSourceEventListener,
    DrmSessionEventListener {

    /**
     * Receives ad playback state update requests when the [Timeline] of the content media
     * source has changed.
     */
    fun interface AdPlaybackStateUpdater {
        fun onAdPlaybackStateUpdateRequested(contentTimeline: Timeline): Boolean
    }

    private val mediaPeriods: ListMultimap<Pair<Long, Any>, SharedMediaPeriod> = ArrayListMultimap.create()
    private val mediaSourceEventDispatcherWithoutId: MediaSourceEventListener.EventDispatcher =
        createEventDispatcher(/* mediaPeriodId= */ null)
    private val drmEventDispatcherWithoutId: DrmSessionEventListener.EventDispatcher =
        createDrmEventDispatcher(/* mediaPeriodId= */ null)

    @GuardedBy("this")
    private var playbackHandler: Handler? = null

    private var lastUsedMediaPeriod: SharedMediaPeriod? = null
    private var contentTimeline: Timeline? = null
    private var adPlaybackStates: ImmutableMap<Any, AdPlaybackState> = ImmutableMap.of()

    /**
     * Sets the map of [AdPlaybackState] published by this source.
     */
    fun setAdPlaybackStates(adPlaybackStates: ImmutableMap<Any, AdPlaybackState>) {
        checkArgument(!adPlaybackStates.isEmpty())
        val adsId = checkNotNull(adPlaybackStates.values.asList()[0].adsId)
        for (entry in adPlaybackStates.entries) {
            val periodUid = entry.key
            val adPlaybackState = entry.value
            checkArgument(Util.areEqual(adsId, adPlaybackState.adsId))
            val oldAdPlaybackState = this.adPlaybackStates[periodUid]
            if (oldAdPlaybackState != null) {
                for (adGroupIndex in adPlaybackState.removedAdGroupCount until adPlaybackState.adGroupCount) {
                    val adGroup = adPlaybackState.getAdGroup(adGroupIndex)
                    checkArgument(adGroup.isServerSideInserted)
                    if (adGroupIndex < oldAdPlaybackState.adGroupCount &&
                        getAdCountInGroup(adPlaybackState, adGroupIndex) < getAdCountInGroup(oldAdPlaybackState, adGroupIndex)
                    ) {
                        val nextAdGroup = adPlaybackState.getAdGroup(adGroupIndex + 1)
                        val sumOfSplitContentResumeOffsetUs =
                            adGroup.contentResumeOffsetUs + nextAdGroup.contentResumeOffsetUs
                        val oldAdGroup = oldAdPlaybackState.getAdGroup(adGroupIndex)
                        checkArgument(sumOfSplitContentResumeOffsetUs == oldAdGroup.contentResumeOffsetUs)
                        checkArgument(adGroup.timeUs + adGroup.contentResumeOffsetUs == nextAdGroup.timeUs)
                    }
                    if (adGroup.timeUs == C.TIME_END_OF_SOURCE) {
                        checkArgument(getAdCountInGroup(adPlaybackState, adGroupIndex) == 0)
                    }
                }
            }
        }
        synchronized(this) {
            val handler = playbackHandler
            if (handler == null) {
                this.adPlaybackStates = adPlaybackStates
            } else {
                handler.post {
                    for (mediaPeriod in mediaPeriods.values()) {
                        val state = adPlaybackStates[mediaPeriod.periodUid]
                        if (state != null) {
                            mediaPeriod.updateAdPlaybackState(state)
                        }
                    }
                    if (lastUsedMediaPeriod != null) {
                        val state = adPlaybackStates[lastUsedMediaPeriod!!.periodUid]
                        if (state != null) {
                            lastUsedMediaPeriod!!.updateAdPlaybackState(state)
                        }
                    }
                    this.adPlaybackStates = adPlaybackStates
                    if (contentTimeline != null) {
                        refreshSourceInfo(
                            ServerSideAdInsertionTimeline(contentTimeline!!, adPlaybackStates),
                        )
                    }
                }
            }
        }
    }

    override fun getMediaItem(): MediaItem {
        return mediaSource.getMediaItem()!!
    }

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        val handler = Util.createHandlerForCurrentLooper()
        synchronized(this) {
            playbackHandler = handler
        }
        mediaSource.addEventListener(handler, this)
        mediaSource.addDrmEventListener(handler, this)
        mediaSource.prepareSource(this, mediaTransferListener, getPlayerId())
    }

    @Throws(IOException::class)
    override fun maybeThrowSourceInfoRefreshError() {
        mediaSource.maybeThrowSourceInfoRefreshError()
    }

    override fun enableInternal() {
        mediaSource.enable(this)
    }

    override fun disableInternal() {
        releaseLastUsedMediaPeriod()
        mediaSource.disable(this)
    }

    override fun onSourceInfoRefreshed(source: MediaSource?, timeline: Timeline?) {
        val validTimeline = timeline!!
        this.contentTimeline = validTimeline
        if ((adPlaybackStateUpdater == null || !adPlaybackStateUpdater.onAdPlaybackStateUpdateRequested(validTimeline)) &&
            !adPlaybackStates.isEmpty()
        ) {
            refreshSourceInfo(ServerSideAdInsertionTimeline(validTimeline, adPlaybackStates))
        }
    }

    override fun releaseSourceInternal() {
        releaseLastUsedMediaPeriod()
        contentTimeline = null
        synchronized(this) {
            playbackHandler = null
        }
        mediaSource.releaseSource(this)
        mediaSource.removeEventListener(this)
        mediaSource.removeDrmEventListener(this)
    }

    override fun createPeriod(
        id: MediaSource.MediaPeriodId?,
        allocator: Allocator?,
        startPositionUs: Long,
    ): MediaPeriod {
        val validId = id!!
        val validAllocator = allocator!!
        var sharedPeriod: SharedMediaPeriod? = null
        val sharedMediaPeriodKey = Pair(validId.windowSequenceNumber, validId.periodUid)
        var reusedSharedPeriod = false
        if (lastUsedMediaPeriod != null) {
            if (lastUsedMediaPeriod!!.periodUid == validId.periodUid) {
                sharedPeriod = lastUsedMediaPeriod
                mediaPeriods.put(sharedMediaPeriodKey, sharedPeriod)
                reusedSharedPeriod = true
            } else {
                lastUsedMediaPeriod!!.release(mediaSource)
            }
            lastUsedMediaPeriod = null
        }
        if (sharedPeriod == null) {
            val lastExistingPeriod = Iterables.getLast(mediaPeriods.get(sharedMediaPeriodKey), null)
            if (lastExistingPeriod != null && lastExistingPeriod.canReuseMediaPeriod(validId, startPositionUs)) {
                sharedPeriod = lastExistingPeriod
            } else {
                val adPlaybackState = checkNotNull(adPlaybackStates[validId.periodUid])!!
                val streamPositionUs = getStreamPositionUs(startPositionUs, validId, adPlaybackState)
                sharedPeriod =
                    SharedMediaPeriod(
                        mediaSource.createPeriod(
                            MediaSource.MediaPeriodId(validId.periodUid, validId.windowSequenceNumber),
                            validAllocator,
                            streamPositionUs,
                        )!!,
                        validId.periodUid,
                        adPlaybackState,
                    )
                mediaPeriods.put(sharedMediaPeriodKey, sharedPeriod)
            }
        }
        val mediaPeriod =
            MediaPeriodImpl(
                sharedPeriod, validId, createEventDispatcher(validId), createDrmEventDispatcher(validId),
            )
        sharedPeriod.add(mediaPeriod)
        if (reusedSharedPeriod && sharedPeriod.trackSelections.isNotEmpty()) {
            mediaPeriod.seekToUs(startPositionUs)
        }
        return mediaPeriod
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod?) {
        val mediaPeriodImpl = mediaPeriod as MediaPeriodImpl
        mediaPeriodImpl.sharedPeriod.remove(mediaPeriodImpl)
        if (mediaPeriodImpl.sharedPeriod.isUnused()) {
            mediaPeriods.remove(
                Pair(
                    mediaPeriodImpl.mediaPeriodId.windowSequenceNumber,
                    mediaPeriodImpl.mediaPeriodId.periodUid,
                ),
                mediaPeriodImpl.sharedPeriod,
            )
            if (mediaPeriods.isEmpty) {
                lastUsedMediaPeriod = mediaPeriodImpl.sharedPeriod
            } else {
                mediaPeriodImpl.sharedPeriod.release(mediaSource)
            }
        }
    }

    override fun onDrmSessionAcquired(
        windowIndex: Int,
        mediaPeriodId: MediaSource.MediaPeriodId?,
        @DrmSession.State state: Int,
    ) {
        val mediaPeriod = getMediaPeriodForEvent(mediaPeriodId, /* mediaLoadData= */ null, /* useLoadingPeriod= */ true)
        if (mediaPeriod == null) {
            drmEventDispatcherWithoutId.drmSessionAcquired(state)
        } else {
            mediaPeriod.drmEventDispatcher.drmSessionAcquired(state)
        }
    }

    override fun onDrmKeysLoaded(windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?) {
        val mediaPeriod = getMediaPeriodForEvent(mediaPeriodId, /* mediaLoadData= */ null, /* useLoadingPeriod= */ false)
        if (mediaPeriod == null) {
            drmEventDispatcherWithoutId.drmKeysLoaded()
        } else {
            mediaPeriod.drmEventDispatcher.drmKeysLoaded()
        }
    }

    override fun onDrmSessionManagerError(
        windowIndex: Int,
        mediaPeriodId: MediaSource.MediaPeriodId?,
        error: Exception?,
    ) {
        val mediaPeriod = getMediaPeriodForEvent(mediaPeriodId, /* mediaLoadData= */ null, /* useLoadingPeriod= */ false)
        if (mediaPeriod == null) {
            drmEventDispatcherWithoutId.drmSessionManagerError(checkNotNull(error))
        } else {
            mediaPeriod.drmEventDispatcher.drmSessionManagerError(checkNotNull(error))
        }
    }

    override fun onDrmKeysRestored(windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?) {
        val mediaPeriod = getMediaPeriodForEvent(mediaPeriodId, /* mediaLoadData= */ null, /* useLoadingPeriod= */ false)
        if (mediaPeriod == null) {
            drmEventDispatcherWithoutId.drmKeysRestored()
        } else {
            mediaPeriod.drmEventDispatcher.drmKeysRestored()
        }
    }

    override fun onDrmKeysRemoved(windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?) {
        val mediaPeriod = getMediaPeriodForEvent(mediaPeriodId, /* mediaLoadData= */ null, /* useLoadingPeriod= */ false)
        if (mediaPeriod == null) {
            drmEventDispatcherWithoutId.drmKeysRemoved()
        } else {
            mediaPeriod.drmEventDispatcher.drmKeysRemoved()
        }
    }

    override fun onDrmSessionReleased(windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?) {
        val mediaPeriod = getMediaPeriodForEvent(mediaPeriodId, /* mediaLoadData= */ null, /* useLoadingPeriod= */ false)
        if (mediaPeriod == null) {
            drmEventDispatcherWithoutId.drmSessionReleased()
        } else {
            mediaPeriod.drmEventDispatcher.drmSessionReleased()
        }
    }

    override fun onLoadStarted(
        windowIndex: Int,
        mediaPeriodId: MediaSource.MediaPeriodId?,
        loadEventInfo: LoadEventInfo?,
        mediaLoadData: MediaLoadData?,
    ) {
        val mediaPeriod = getMediaPeriodForEvent(mediaPeriodId, mediaLoadData, /* useLoadingPeriod= */ true)
        val validLoadEventInfo = loadEventInfo!!
        val validMediaLoadData = mediaLoadData!!
        if (mediaPeriod == null) {
            mediaSourceEventDispatcherWithoutId.loadStarted(validLoadEventInfo, validMediaLoadData)
        } else {
            mediaPeriod.sharedPeriod.onLoadStarted(validLoadEventInfo, validMediaLoadData)
            mediaPeriod.mediaSourceEventDispatcher.loadStarted(
                validLoadEventInfo,
                correctMediaLoadData(
                    mediaPeriod,
                    validMediaLoadData,
                    checkNotNull(adPlaybackStates[mediaPeriod.mediaPeriodId.periodUid])!!,
                ),
            )
        }
    }

    override fun onLoadCompleted(
        windowIndex: Int,
        mediaPeriodId: MediaSource.MediaPeriodId?,
        loadEventInfo: LoadEventInfo?,
        mediaLoadData: MediaLoadData?,
    ) {
        val mediaPeriod = getMediaPeriodForEvent(mediaPeriodId, mediaLoadData, /* useLoadingPeriod= */ true)
        val validLoadEventInfo = loadEventInfo!!
        val validMediaLoadData = mediaLoadData!!
        if (mediaPeriod == null) {
            mediaSourceEventDispatcherWithoutId.loadCompleted(validLoadEventInfo, validMediaLoadData)
        } else {
            mediaPeriod.sharedPeriod.onLoadFinished(validLoadEventInfo)
            mediaPeriod.mediaSourceEventDispatcher.loadCompleted(
                validLoadEventInfo,
                correctMediaLoadData(
                    mediaPeriod,
                    validMediaLoadData,
                    checkNotNull(adPlaybackStates[mediaPeriod.mediaPeriodId.periodUid])!!,
                ),
            )
        }
    }

    override fun onLoadCanceled(
        windowIndex: Int,
        mediaPeriodId: MediaSource.MediaPeriodId?,
        loadEventInfo: LoadEventInfo?,
        mediaLoadData: MediaLoadData?,
    ) {
        val mediaPeriod = getMediaPeriodForEvent(mediaPeriodId, mediaLoadData, /* useLoadingPeriod= */ true)
        val validLoadEventInfo = loadEventInfo!!
        val validMediaLoadData = mediaLoadData!!
        if (mediaPeriod == null) {
            mediaSourceEventDispatcherWithoutId.loadCanceled(validLoadEventInfo, validMediaLoadData)
        } else {
            mediaPeriod.sharedPeriod.onLoadFinished(validLoadEventInfo)
            mediaPeriod.mediaSourceEventDispatcher.loadCanceled(
                validLoadEventInfo,
                correctMediaLoadData(
                    mediaPeriod,
                    validMediaLoadData,
                    checkNotNull(adPlaybackStates[mediaPeriod.mediaPeriodId.periodUid])!!,
                ),
            )
        }
    }

    override fun onLoadError(
        windowIndex: Int,
        mediaPeriodId: MediaSource.MediaPeriodId?,
        loadEventInfo: LoadEventInfo?,
        mediaLoadData: MediaLoadData?,
        error: IOException?,
        wasCanceled: Boolean,
    ) {
        val mediaPeriod = getMediaPeriodForEvent(mediaPeriodId, mediaLoadData, /* useLoadingPeriod= */ true)
        val validLoadEventInfo = loadEventInfo!!
        val validMediaLoadData = mediaLoadData!!
        val validError = checkNotNull(error)
        if (mediaPeriod == null) {
            mediaSourceEventDispatcherWithoutId.loadError(
                validLoadEventInfo, validMediaLoadData, validError, wasCanceled,
            )
        } else {
            if (wasCanceled) {
                mediaPeriod.sharedPeriod.onLoadFinished(validLoadEventInfo)
            }
            mediaPeriod.mediaSourceEventDispatcher.loadError(
                validLoadEventInfo,
                correctMediaLoadData(
                    mediaPeriod,
                    validMediaLoadData,
                    checkNotNull(adPlaybackStates[mediaPeriod.mediaPeriodId.periodUid])!!,
                ),
                validError,
                wasCanceled,
            )
        }
    }

    override fun onUpstreamDiscarded(
        windowIndex: Int,
        mediaPeriodId: MediaSource.MediaPeriodId?,
        mediaLoadData: MediaLoadData?,
    ) {
        val mediaPeriod = getMediaPeriodForEvent(mediaPeriodId, mediaLoadData, /* useLoadingPeriod= */ false)
        val validMediaLoadData = mediaLoadData!!
        if (mediaPeriod == null) {
            mediaSourceEventDispatcherWithoutId.upstreamDiscarded(validMediaLoadData)
        } else {
            mediaPeriod.mediaSourceEventDispatcher.upstreamDiscarded(
                correctMediaLoadData(
                    mediaPeriod,
                    validMediaLoadData,
                    checkNotNull(adPlaybackStates[mediaPeriod.mediaPeriodId.periodUid])!!,
                ),
            )
        }
    }

    override fun onDownstreamFormatChanged(
        windowIndex: Int,
        mediaPeriodId: MediaSource.MediaPeriodId?,
        mediaLoadData: MediaLoadData?,
    ) {
        val mediaPeriod = getMediaPeriodForEvent(mediaPeriodId, mediaLoadData, /* useLoadingPeriod= */ false)
        val validMediaLoadData = mediaLoadData!!
        if (mediaPeriod == null) {
            mediaSourceEventDispatcherWithoutId.downstreamFormatChanged(validMediaLoadData)
        } else {
            mediaPeriod.sharedPeriod.onDownstreamFormatChanged(mediaPeriod, validMediaLoadData)
            mediaPeriod.mediaSourceEventDispatcher.downstreamFormatChanged(
                correctMediaLoadData(
                    mediaPeriod,
                    validMediaLoadData,
                    checkNotNull(adPlaybackStates[mediaPeriod.mediaPeriodId.periodUid])!!,
                ),
            )
        }
    }

    private fun releaseLastUsedMediaPeriod() {
        if (lastUsedMediaPeriod != null) {
            lastUsedMediaPeriod!!.release(mediaSource)
            lastUsedMediaPeriod = null
        }
    }

    private fun getMediaPeriodForEvent(
        mediaPeriodId: MediaSource.MediaPeriodId?,
        mediaLoadData: MediaLoadData?,
        useLoadingPeriod: Boolean,
    ): MediaPeriodImpl? {
        if (mediaPeriodId == null) {
            return null
        }
        val periods = mediaPeriods.get(Pair(mediaPeriodId.windowSequenceNumber, mediaPeriodId.periodUid))
        if (periods.isEmpty()) {
            return null
        }
        if (useLoadingPeriod) {
            val loadingPeriod = Iterables.getLast(periods)
            return loadingPeriod.loadingPeriod ?: Iterables.getLast(loadingPeriod.mediaPeriods)
        }
        for (i in periods.indices) {
            val period = periods[i].getMediaPeriodForEvent(mediaLoadData)
            if (period != null) {
                return period
            }
        }
        return periods[0].mediaPeriods[0]
    }

    private class SharedMediaPeriod(
        private val actualMediaPeriod: MediaPeriod,
        val periodUid: Any,
        private var adPlaybackState: AdPlaybackState,
    ) : MediaPeriod.Callback {

        val mediaPeriods: MutableList<MediaPeriodImpl> = ArrayList()
        private val activeLoads: MutableMap<Long, Pair<LoadEventInfo, MediaLoadData>> = HashMap()

        var loadingPeriod: MediaPeriodImpl? = null
        private var hasStartedPreparing: Boolean = false
        private var isPrepared: Boolean = false
        var trackSelections: Array<ExoTrackSelection?> = emptyArray()
        var sampleStreams: Array<SampleStream?> = emptyArray()
        var lastDownstreamFormatChangeData: Array<MediaLoadData?> = emptyArray()

        fun updateAdPlaybackState(adPlaybackState: AdPlaybackState) {
            this.adPlaybackState = adPlaybackState
        }

        fun add(mediaPeriod: MediaPeriodImpl) {
            mediaPeriods.add(mediaPeriod)
        }

        fun remove(mediaPeriod: MediaPeriodImpl) {
            if (mediaPeriod == loadingPeriod) {
                loadingPeriod = null
                activeLoads.clear()
            }
            mediaPeriods.remove(mediaPeriod)
        }

        fun isUnused(): Boolean {
            return mediaPeriods.isEmpty()
        }

        fun release(mediaSource: MediaSource) {
            mediaSource.releasePeriod(actualMediaPeriod)
        }

        fun canReuseMediaPeriod(id: MediaSource.MediaPeriodId, positionUs: Long): Boolean {
            val previousPeriod = Iterables.getLast(mediaPeriods)
            val previousEndPositionUs =
                getStreamPositionUs(
                    getMediaPeriodEndPositionUs(previousPeriod, adPlaybackState),
                    previousPeriod.mediaPeriodId,
                    adPlaybackState,
                )
            val startPositionUs = getStreamPositionUs(positionUs, id, adPlaybackState)
            return startPositionUs == previousEndPositionUs
        }

        fun getMediaPeriodForEvent(mediaLoadData: MediaLoadData?): MediaPeriodImpl? {
            if (mediaLoadData != null && mediaLoadData.mediaStartTimeMs != C.TIME_UNSET) {
                for (i in mediaPeriods.indices) {
                    val mediaPeriod = mediaPeriods[i]
                    val startTimeInPeriodUs =
                        getMediaPeriodPositionUs(
                            Util.msToUs(mediaLoadData.mediaStartTimeMs),
                            mediaPeriod.mediaPeriodId,
                            adPlaybackState,
                        )
                    val mediaPeriodEndPositionUs = getMediaPeriodEndPositionUs(mediaPeriod, adPlaybackState)
                    if (startTimeInPeriodUs >= 0 && startTimeInPeriodUs < mediaPeriodEndPositionUs) {
                        return mediaPeriod
                    }
                }
            }
            return null
        }

        fun prepare(mediaPeriod: MediaPeriodImpl, positionUs: Long) {
            mediaPeriod.lastStartPositionUs = positionUs
            if (hasStartedPreparing) {
                if (isPrepared) {
                    checkNotNull(mediaPeriod.callback)!!.onPrepared(mediaPeriod)
                }
                return
            }
            hasStartedPreparing = true
            val preparePositionUs =
                getStreamPositionUs(positionUs, mediaPeriod.mediaPeriodId, adPlaybackState)
            actualMediaPeriod.prepare(this, preparePositionUs)
        }

        @Throws(IOException::class)
        fun maybeThrowPrepareError() {
            actualMediaPeriod.maybeThrowPrepareError()
        }

        fun getTrackGroups(): TrackGroupArray {
            return actualMediaPeriod.getTrackGroups()!!
        }

        fun getStreamKeys(trackSelections: List<ExoTrackSelection?>?): List<StreamKey?>? {
            @Suppress("UNCHECKED_CAST")
            return actualMediaPeriod.getStreamKeys(trackSelections as List<ExoTrackSelection>?)
        }

        fun continueLoading(mediaPeriod: MediaPeriodImpl, positionUs: Long): Boolean {
            val currentLoadingPeriod = this.loadingPeriod
            if (currentLoadingPeriod != null && mediaPeriod != currentLoadingPeriod) {
                for (loadData in activeLoads.values) {
                    currentLoadingPeriod.mediaSourceEventDispatcher.loadCompleted(
                        loadData.first,
                        correctMediaLoadData(currentLoadingPeriod, loadData.second, adPlaybackState),
                    )
                    mediaPeriod.mediaSourceEventDispatcher.loadStarted(
                        loadData.first, correctMediaLoadData(mediaPeriod, loadData.second, adPlaybackState),
                    )
                }
            }
            this.loadingPeriod = mediaPeriod
            val actualPlaybackPositionUs =
                getStreamPositionUsWithNotYetStartedHandling(mediaPeriod, positionUs)
            return actualMediaPeriod.continueLoading(actualPlaybackPositionUs)
        }

        fun isLoading(mediaPeriod: MediaPeriodImpl): Boolean {
            return mediaPeriod == loadingPeriod && actualMediaPeriod.isLoading()
        }

        fun getBufferedPositionUs(mediaPeriod: MediaPeriodImpl): Long {
            return getMediaPeriodPositionUsWithEndOfSourceHandling(
                mediaPeriod, actualMediaPeriod.getBufferedPositionUs(),
            )
        }

        fun getNextLoadPositionUs(mediaPeriod: MediaPeriodImpl): Long {
            return getMediaPeriodPositionUsWithEndOfSourceHandling(
                mediaPeriod, actualMediaPeriod.getNextLoadPositionUs(),
            )
        }

        fun seekToUs(mediaPeriod: MediaPeriodImpl, positionUs: Long): Long {
            val actualRequestedPositionUs =
                getStreamPositionUs(positionUs, mediaPeriod.mediaPeriodId, adPlaybackState)
            val newActualPositionUs = actualMediaPeriod.seekToUs(actualRequestedPositionUs)
            return getMediaPeriodPositionUs(
                newActualPositionUs, mediaPeriod.mediaPeriodId, adPlaybackState,
            )
        }

        fun getAdjustedSeekPositionUs(
            mediaPeriod: MediaPeriodImpl,
            positionUs: Long,
            seekParameters: SeekParameters?,
        ): Long {
            val actualRequestedPositionUs =
                getStreamPositionUs(positionUs, mediaPeriod.mediaPeriodId, adPlaybackState)
            val adjustedActualPositionUs =
                actualMediaPeriod.getAdjustedSeekPositionUs(actualRequestedPositionUs, seekParameters!!)
            return getMediaPeriodPositionUs(
                adjustedActualPositionUs, mediaPeriod.mediaPeriodId, adPlaybackState,
            )
        }

        fun discardBuffer(mediaPeriod: MediaPeriodImpl, positionUs: Long, toKeyframe: Boolean) {
            val actualPositionUs =
                getStreamPositionUs(positionUs, mediaPeriod.mediaPeriodId, adPlaybackState)
            actualMediaPeriod.discardBuffer(actualPositionUs, toKeyframe)
        }

        fun reevaluateBuffer(mediaPeriod: MediaPeriodImpl, positionUs: Long) {
            actualMediaPeriod.reevaluateBuffer(
                getStreamPositionUsWithNotYetStartedHandling(mediaPeriod, positionUs),
            )
        }

        fun readDiscontinuity(mediaPeriod: MediaPeriodImpl): Long {
            if (mediaPeriod != mediaPeriods[0]) {
                return C.TIME_UNSET
            }
            val actualDiscontinuityPositionUs = actualMediaPeriod.readDiscontinuity()
            return if (actualDiscontinuityPositionUs == C.TIME_UNSET) {
                C.TIME_UNSET
            } else {
                getMediaPeriodPositionUs(
                    actualDiscontinuityPositionUs, mediaPeriod.mediaPeriodId, adPlaybackState,
                )
            }
        }

        fun selectTracks(
            mediaPeriod: MediaPeriodImpl,
            selections: Array<ExoTrackSelection?>?,
            mayRetainStreamFlags: BooleanArray?,
            streams: Array<SampleStream?>?,
            streamResetFlags: BooleanArray?,
            positionUs: Long,
        ): Long {
            val validSelections = selections!!
            val validStreams = streams!!
            val validRetain = mayRetainStreamFlags!!
            val validReset = streamResetFlags!!

            mediaPeriod.lastStartPositionUs = positionUs
            if (mediaPeriod == mediaPeriods[0]) {
                trackSelections = Arrays.copyOf(validSelections, validSelections.size)
                val requestedPositionUs =
                    getStreamPositionUs(positionUs, mediaPeriod.mediaPeriodId, adPlaybackState)
                val realStreams =
                    if (sampleStreams.isEmpty()) {
                        arrayOfNulls<SampleStream>(validSelections.size)
                    } else {
                        Arrays.copyOf(sampleStreams, sampleStreams.size)
                    }
                val startPositionUs =
                    actualMediaPeriod.selectTracks(
                        validSelections,
                        validRetain,
                        realStreams,
                        validReset,
                        requestedPositionUs,
                    )
                this.sampleStreams = Arrays.copyOf(realStreams, realStreams.size)
                lastDownstreamFormatChangeData =
                    Arrays.copyOf(lastDownstreamFormatChangeData, realStreams.size)
                for (i in realStreams.indices) {
                    if (realStreams[i] == null) {
                        validStreams[i] = null
                        lastDownstreamFormatChangeData[i] = null
                    } else if (validStreams[i] == null || validReset[i]) {
                        validStreams[i] = SampleStreamImpl(mediaPeriod, /* streamIndex= */ i)
                        lastDownstreamFormatChangeData[i] = null
                    }
                }
                return getMediaPeriodPositionUs(
                    startPositionUs, mediaPeriod.mediaPeriodId, adPlaybackState,
                )
            }
            for (i in validSelections.indices) {
                if (validSelections[i] != null) {
                    validReset[i] = !validRetain[i] || validStreams[i] == null
                    if (validReset[i]) {
                        validStreams[i] =
                            if (Util.areEqual(trackSelections[i], validSelections[i])) {
                                SampleStreamImpl(mediaPeriod, /* streamIndex= */ i)
                            } else {
                                EmptySampleStream()
                            }
                    }
                } else {
                    validStreams[i] = null
                    validReset[i] = true
                }
            }
            return positionUs
        }

        fun readData(
            mediaPeriod: MediaPeriodImpl,
            streamIndex: Int,
            formatHolder: FormatHolder?,
            buffer: DecoderInputBuffer?,
            readFlags: Int,
        ): Int {
            val peekingFlags = readFlags or SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA
            val validStream = sampleStreams[streamIndex]!!
            val validHolder = formatHolder!!
            val validBuffer = buffer!!
            val result = validStream.readData(validHolder, validBuffer, peekingFlags)
            val adjustedTimeUs =
                getMediaPeriodPositionUsWithEndOfSourceHandling(mediaPeriod, validBuffer.timeUs)
            if ((result == C.RESULT_BUFFER_READ && adjustedTimeUs == C.TIME_END_OF_SOURCE) ||
                (result == C.RESULT_NOTHING_READ &&
                    getBufferedPositionUs(mediaPeriod) == C.TIME_END_OF_SOURCE &&
                    !validBuffer.waitingForKeys)
            ) {
                maybeNotifyDownstreamFormatChanged(mediaPeriod, streamIndex)
                validBuffer.clear()
                validBuffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
                return C.RESULT_BUFFER_READ
            }
            if (result == C.RESULT_BUFFER_READ) {
                maybeNotifyDownstreamFormatChanged(mediaPeriod, streamIndex)
                validStream.readData(validHolder, validBuffer, readFlags)
                validBuffer.timeUs = adjustedTimeUs
            }
            return result
        }

        fun skipData(mediaPeriod: MediaPeriodImpl, streamIndex: Int, positionUs: Long): Int {
            val actualPositionUs =
                getStreamPositionUs(positionUs, mediaPeriod.mediaPeriodId, adPlaybackState)
            return sampleStreams[streamIndex]!!.skipData(actualPositionUs)
        }

        fun isReady(streamIndex: Int): Boolean {
            return sampleStreams[streamIndex]!!.isReady()
        }

        @Throws(IOException::class)
        fun maybeThrowError(streamIndex: Int) {
            sampleStreams[streamIndex]!!.maybeThrowError()
        }

        fun onDownstreamFormatChanged(
            mediaPeriod: MediaPeriodImpl,
            mediaLoadData: MediaLoadData,
        ) {
            val streamIndex = findMatchingStreamIndex(mediaLoadData)
            if (streamIndex != C.INDEX_UNSET) {
                lastDownstreamFormatChangeData[streamIndex] = mediaLoadData
                mediaPeriod.hasNotifiedDownstreamFormatChange[streamIndex] = true
            }
        }

        fun onLoadStarted(loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) {
            activeLoads[loadEventInfo.loadTaskId] = Pair.create(loadEventInfo, mediaLoadData)
        }

        fun onLoadFinished(loadEventInfo: LoadEventInfo) {
            activeLoads.remove(loadEventInfo.loadTaskId)
        }

        override fun onPrepared(actualMediaPeriod: MediaPeriod?) {
            isPrepared = true
            for (i in mediaPeriods.indices) {
                val mediaPeriod = mediaPeriods[i]
                if (mediaPeriod.callback != null) {
                    mediaPeriod.callback!!.onPrepared(mediaPeriod)
                }
            }
        }

        override fun onContinueLoadingRequested(source: MediaPeriod?) {
            if (loadingPeriod == null) {
                return
            }
            checkNotNull(loadingPeriod!!.callback)!!.onContinueLoadingRequested(loadingPeriod)
        }

        private fun getStreamPositionUsWithNotYetStartedHandling(
            mediaPeriod: MediaPeriodImpl,
            positionUs: Long,
        ): Long {
            if (positionUs < mediaPeriod.lastStartPositionUs) {
                val actualStartPositionUs =
                    getStreamPositionUs(
                        mediaPeriod.lastStartPositionUs, mediaPeriod.mediaPeriodId, adPlaybackState,
                    )
                return actualStartPositionUs - (mediaPeriod.lastStartPositionUs - positionUs)
            }
            return getStreamPositionUs(positionUs, mediaPeriod.mediaPeriodId, adPlaybackState)
        }

        private fun getMediaPeriodPositionUsWithEndOfSourceHandling(
            mediaPeriod: MediaPeriodImpl,
            positionUs: Long,
        ): Long {
            if (positionUs == C.TIME_END_OF_SOURCE) {
                return C.TIME_END_OF_SOURCE
            }
            val mediaPeriodPositionUs =
                getMediaPeriodPositionUs(positionUs, mediaPeriod.mediaPeriodId, adPlaybackState)
            val endPositionUs = getMediaPeriodEndPositionUs(mediaPeriod, adPlaybackState)
            return if (mediaPeriodPositionUs >= endPositionUs) C.TIME_END_OF_SOURCE else mediaPeriodPositionUs
        }

        private fun findMatchingStreamIndex(mediaLoadData: MediaLoadData): Int {
            if (mediaLoadData.trackFormat == null) {
                return C.INDEX_UNSET
            }
            for (i in trackSelections.indices) {
                if (trackSelections[i] != null) {
                    val trackGroup = trackSelections[i]!!.getTrackGroup()!!
                    val isPrimaryTrackGroup =
                        mediaLoadData.trackType == C.TRACK_TYPE_DEFAULT &&
                            trackGroup == getTrackGroups()[0]
                    for (j in 0 until trackGroup.length) {
                        val format = trackGroup.getFormat(j)
                        if (format == mediaLoadData.trackFormat ||
                            (isPrimaryTrackGroup &&
                                format.id != null &&
                                format.id == mediaLoadData.trackFormat!!.id)
                        ) {
                            return i
                        }
                    }
                }
            }
            return C.INDEX_UNSET
        }

        private fun maybeNotifyDownstreamFormatChanged(mediaPeriod: MediaPeriodImpl, streamIndex: Int) {
            if (!mediaPeriod.hasNotifiedDownstreamFormatChange[streamIndex] &&
                lastDownstreamFormatChangeData[streamIndex] != null
            ) {
                mediaPeriod.hasNotifiedDownstreamFormatChange[streamIndex] = true
                mediaPeriod.mediaSourceEventDispatcher.downstreamFormatChanged(
                    correctMediaLoadData(
                        mediaPeriod, lastDownstreamFormatChangeData[streamIndex]!!, adPlaybackState,
                    ),
                )
            }
        }
    }

    private class ServerSideAdInsertionTimeline(
        contentTimeline: Timeline,
        private val adPlaybackStates: ImmutableMap<Any, AdPlaybackState>,
    ) : ForwardingTimeline(contentTimeline) {

        init {
            checkState(contentTimeline.windowCount == 1)
            val period = Period()
            for (i in 0 until contentTimeline.periodCount) {
                contentTimeline.getPeriod(/* periodIndex= */ i, period, /* setIds= */ true)
                checkState(adPlaybackStates.containsKey(checkNotNull(period.uid)))
            }
        }

        override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
            super.getWindow(windowIndex, window, defaultPositionProjectionUs)
            val period = Period()
            val firstPeriodUid =
                checkNotNull(getPeriod(window.firstPeriodIndex, period, /* setIds= */ true).uid)
            val firstAdPlaybackState = checkNotNull(adPlaybackStates[firstPeriodUid])!!
            val positionInPeriodUs =
                getMediaPeriodPositionUsForContent(
                    window.positionInFirstPeriodUs,
                    /* nextAdGroupIndex= */ C.INDEX_UNSET,
                    firstAdPlaybackState,
                )
            if (window.durationUs == C.TIME_UNSET) {
                if (firstAdPlaybackState.contentDurationUs != C.TIME_UNSET) {
                    window.durationUs = firstAdPlaybackState.contentDurationUs - positionInPeriodUs
                }
            } else {
                val originalLastPeriod =
                    super.getPeriod(/* periodIndex= */ window.lastPeriodIndex, period, /* setIds= */ true)
                val originalLastPeriodPositionInWindowUs = originalLastPeriod.positionInWindowUs
                val lastAdPlaybackState = checkNotNull(adPlaybackStates[originalLastPeriod.uid])
                val adjustedLastPeriod = getPeriod(/* periodIndex= */ window.lastPeriodIndex, period)
                val originalWindowDurationInLastPeriodUs =
                    window.durationUs - originalLastPeriodPositionInWindowUs
                val adjustedWindowDurationInLastPeriodUs =
                    getMediaPeriodPositionUsForContent(
                        originalWindowDurationInLastPeriodUs,
                        /* nextAdGroupIndex= */ C.INDEX_UNSET,
                        lastAdPlaybackState,
                    )
                window.durationUs =
                    adjustedLastPeriod.positionInWindowUs + adjustedWindowDurationInLastPeriodUs
            }
            window.positionInFirstPeriodUs = positionInPeriodUs
            return window
        }

        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
            super.getPeriod(periodIndex, period, /* setIds= */ true)
            val adPlaybackState = checkNotNull(adPlaybackStates[period.uid])!!
            var durationUs = period.durationUs
            durationUs = if (durationUs == C.TIME_UNSET) {
                adPlaybackState.contentDurationUs
            } else {
                getMediaPeriodPositionUsForContent(
                    durationUs, /* nextAdGroupIndex= */ C.INDEX_UNSET, adPlaybackState,
                )
            }
            var positionInWindowUs = 0L
            val innerPeriod = Period()
            for (i in 0 until periodIndex + 1) {
                timeline.getPeriod(/* periodIndex= */ i, innerPeriod, /* setIds= */ true)
                val innerAdPlaybackState = checkNotNull(adPlaybackStates[innerPeriod.uid])
                if (i == 0) {
                    positionInWindowUs =
                        -getMediaPeriodPositionUsForContent(
                            -innerPeriod.positionInWindowUs,
                            /* nextAdGroupIndex= */ C.INDEX_UNSET,
                            innerAdPlaybackState,
                        )
                }
                if (i != periodIndex) {
                    positionInWindowUs +=
                        getMediaPeriodPositionUsForContent(
                            innerPeriod.durationUs,
                            /* nextAdGroupIndex= */ C.INDEX_UNSET,
                            innerAdPlaybackState,
                        )
                }
            }
            period.set(
                period.id,
                period.uid,
                period.windowIndex,
                durationUs,
                positionInWindowUs,
                adPlaybackState,
                period.isPlaceholder,
            )
            return period
        }
    }

    private class MediaPeriodImpl(
        val sharedPeriod: SharedMediaPeriod,
        val mediaPeriodId: MediaSource.MediaPeriodId,
        val mediaSourceEventDispatcher: MediaSourceEventListener.EventDispatcher,
        val drmEventDispatcher: DrmSessionEventListener.EventDispatcher,
    ) : MediaPeriod {

        var callback: MediaPeriod.Callback? = null
        var lastStartPositionUs: Long = 0
        var hasNotifiedDownstreamFormatChange: BooleanArray = BooleanArray(0)

        override fun prepare(callback: MediaPeriod.Callback?, positionUs: Long) {
            this.callback = callback
            sharedPeriod.prepare(this, positionUs)
        }

        @Throws(IOException::class)
        override fun maybeThrowPrepareError() {
            sharedPeriod.maybeThrowPrepareError()
        }

        override fun getTrackGroups(): TrackGroupArray {
            return sharedPeriod.getTrackGroups()
        }

        override fun getStreamKeys(trackSelections: List<ExoTrackSelection?>?): List<StreamKey?>? {
            return sharedPeriod.getStreamKeys(trackSelections)
        }

        override fun selectTracks(
            selections: Array<ExoTrackSelection?>?,
            mayRetainStreamFlags: BooleanArray?,
            streams: Array<SampleStream?>?,
            streamResetFlags: BooleanArray?,
            positionUs: Long,
        ): Long {
            val validStreams = streams!!
            if (hasNotifiedDownstreamFormatChange.isEmpty()) {
                hasNotifiedDownstreamFormatChange = BooleanArray(validStreams.size)
            }
            return sharedPeriod.selectTracks(
                this,
                selections,
                mayRetainStreamFlags,
                streams,
                streamResetFlags,
                positionUs,
            )
        }

        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
            sharedPeriod.discardBuffer(this, positionUs, toKeyframe)
        }

        override fun readDiscontinuity(): Long {
            return sharedPeriod.readDiscontinuity(this)
        }

        override fun seekToUs(positionUs: Long): Long {
            return sharedPeriod.seekToUs(this, positionUs)
        }

        override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters?): Long {
            return sharedPeriod.getAdjustedSeekPositionUs(this, positionUs, seekParameters)
        }

        override fun getBufferedPositionUs(): Long {
            return sharedPeriod.getBufferedPositionUs(this)
        }

        override fun getNextLoadPositionUs(): Long {
            return sharedPeriod.getNextLoadPositionUs(this)
        }

        override fun continueLoading(positionUs: Long): Boolean {
            return sharedPeriod.continueLoading(this, positionUs)
        }

        override fun isLoading(): Boolean {
            return sharedPeriod.isLoading(this)
        }

        override fun reevaluateBuffer(positionUs: Long) {
            sharedPeriod.reevaluateBuffer(this, positionUs)
        }
    }

    private class SampleStreamImpl(
        private val mediaPeriod: MediaPeriodImpl,
        private val streamIndex: Int,
    ) : SampleStream {

        override fun isReady(): Boolean {
            return mediaPeriod.sharedPeriod.isReady(streamIndex)
        }

        @Throws(IOException::class)
        override fun maybeThrowError() {
            mediaPeriod.sharedPeriod.maybeThrowError(streamIndex)
        }

        override fun readData(
            formatHolder: FormatHolder?,
            buffer: DecoderInputBuffer?,
            readFlags: Int,
        ): Int {
            return mediaPeriod.sharedPeriod.readData(
                mediaPeriod, streamIndex, formatHolder, buffer, readFlags,
            )
        }

        override fun skipData(positionUs: Long): Int {
            return mediaPeriod.sharedPeriod.skipData(mediaPeriod, streamIndex, positionUs)
        }
    }

    companion object {
        private fun getMediaPeriodEndPositionUs(
            mediaPeriod: MediaPeriodImpl,
            adPlaybackState: AdPlaybackState,
        ): Long {
            val id = mediaPeriod.mediaPeriodId
            if (id.isAd) {
                val adGroup = adPlaybackState.getAdGroup(id.adGroupIndex)
                return if (adGroup.count == C.LENGTH_UNSET) 0 else adGroup.durationsUs[id.adIndexInAdGroup]
            }
            if (id.nextAdGroupIndex == C.INDEX_UNSET) {
                return Long.MAX_VALUE
            }
            val nextAdGroup = adPlaybackState.getAdGroup(id.nextAdGroupIndex)
            return if (nextAdGroup.timeUs == C.TIME_END_OF_SOURCE) Long.MAX_VALUE else nextAdGroup.timeUs
        }

        private fun correctMediaLoadData(
            mediaPeriod: MediaPeriodImpl,
            mediaLoadData: MediaLoadData,
            adPlaybackState: AdPlaybackState,
        ): MediaLoadData {
            return MediaLoadData(
                mediaLoadData.dataType,
                mediaLoadData.trackType,
                mediaLoadData.trackFormat,
                mediaLoadData.trackSelectionReason,
                mediaLoadData.trackSelectionData,
                correctMediaLoadDataPositionMs(
                    mediaLoadData.mediaStartTimeMs, mediaPeriod, adPlaybackState,
                ),
                correctMediaLoadDataPositionMs(
                    mediaLoadData.mediaEndTimeMs, mediaPeriod, adPlaybackState,
                ),
            )
        }

        private fun correctMediaLoadDataPositionMs(
            mediaPositionMs: Long,
            mediaPeriod: MediaPeriodImpl,
            adPlaybackState: AdPlaybackState,
        ): Long {
            if (mediaPositionMs == C.TIME_UNSET) {
                return C.TIME_UNSET
            }
            val mediaPositionUs = Util.msToUs(mediaPositionMs)
            val id = mediaPeriod.mediaPeriodId
            val correctedPositionUs =
                if (id.isAd) {
                    getMediaPeriodPositionUsForAd(
                        mediaPositionUs, id.adGroupIndex, id.adIndexInAdGroup, adPlaybackState,
                    )
                } else {
                    getMediaPeriodPositionUsForContent(
                        mediaPositionUs, /* nextAdGroupIndex= */ C.INDEX_UNSET, adPlaybackState,
                    )
                }
            return Util.usToMs(correctedPositionUs)
        }
    }
}
