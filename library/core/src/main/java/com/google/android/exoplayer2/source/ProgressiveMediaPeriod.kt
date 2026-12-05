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
import android.os.Handler
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.FormatHolder
import com.google.android.exoplayer2.ParserException
import com.google.android.exoplayer2.SeekParameters
import com.google.android.exoplayer2.decoder.DecoderInputBuffer
import com.google.android.exoplayer2.drm.DrmSessionEventListener
import com.google.android.exoplayer2.drm.DrmSessionManager
import com.google.android.exoplayer2.extractor.Extractor
import com.google.android.exoplayer2.extractor.ExtractorOutput
import com.google.android.exoplayer2.extractor.PositionHolder
import com.google.android.exoplayer2.extractor.SeekMap
import com.google.android.exoplayer2.extractor.TrackOutput
import com.google.android.exoplayer2.metadata.Metadata
import com.google.android.exoplayer2.metadata.icy.IcyHeaders
import com.google.android.exoplayer2.trackselection.ExoTrackSelection
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSourceUtil
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import com.google.android.exoplayer2.upstream.Loader
import com.google.android.exoplayer2.upstream.StatsDataSource
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.ConditionVariable
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.ParsableByteArray
import com.google.android.exoplayer2.util.Util
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Arrays
import java.util.Collections
import java.util.HashMap
import kotlin.math.max
import kotlin.math.min

/** A [MediaPeriod] that extracts data using an [Extractor]. */
internal class ProgressiveMediaPeriod(
    private val uri: Uri,
    private val dataSource: DataSource,
    private val progressiveMediaExtractor: ProgressiveMediaExtractor,
    private val drmSessionManager: DrmSessionManager,
    private val drmEventDispatcher: DrmSessionEventListener.EventDispatcher,
    private val loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
    private val mediaSourceEventDispatcher: MediaSourceEventListener.EventDispatcher,
    private val listener: Listener,
    private val allocator: Allocator,
    private val customCacheKey: String?,
    private val continueLoadingCheckIntervalBytes: Int,
) : MediaPeriod,
    ExtractorOutput,
    Loader.Callback<ProgressiveMediaPeriod.ExtractingLoadable>,
    Loader.ReleaseCallback,
    SampleQueue.UpstreamFormatChangedListener {

    interface Listener {
        fun onSourceInfoRefreshed(durationUs: Long, isSeekable: Boolean, isLive: Boolean)
    }

    private val loader: Loader = Loader("ProgressiveMediaPeriod")
    private val loadCondition: ConditionVariable = ConditionVariable()
    private val maybeFinishPrepareRunnable: Runnable = Runnable { maybeFinishPrepare() }
    private val onContinueLoadingRequestedRunnable: Runnable = Runnable {
        if (!released) {
            callback!!.onContinueLoadingRequested(this)
        }
    }
    private val handler: Handler = Util.createHandlerForCurrentLooper()

    private var sampleQueueTrackIds: Array<TrackId> = emptyArray()
    private var sampleQueues: Array<SampleQueue> = emptyArray()

    private var callback: MediaPeriod.Callback? = null
    private var icyHeaders: IcyHeaders? = null
    private var sampleQueuesBuilt: Boolean = false

    private var prepared: Boolean = false
    private var haveAudioVideoTracks: Boolean = false
    private var trackState: TrackState? = null
    private var seekMap: SeekMap? = null
    private var durationUs: Long = C.TIME_UNSET
    private var isLive: Boolean = false
    private var dataType: Int = C.DATA_TYPE_MEDIA

    private var seenFirstTrackSelection: Boolean = false
    private var notifyDiscontinuity: Boolean = false
    private var enabledTrackCount: Int = 0
    private var isLengthKnown: Boolean = false

    private var lastSeekPositionUs: Long = 0
    private var pendingResetPositionUs: Long = C.TIME_UNSET
    private var pendingDeferredRetry: Boolean = false

    private var extractedSamplesCountAtStartOfLoad: Int = 0
    private var loadingFinished: Boolean = false
    private var released: Boolean = false

    fun release() {
        if (prepared) {
            for (sampleQueue in sampleQueues) {
                sampleQueue.preRelease()
            }
        }
        loader.release(this)
        handler.removeCallbacksAndMessages(null)
        callback = null
        released = true
    }

    override fun onLoaderReleased() {
        for (sampleQueue in sampleQueues) {
            sampleQueue.release()
        }
        progressiveMediaExtractor.release()
    }

    override fun prepare(callback: MediaPeriod.Callback?, positionUs: Long) {
        this.callback = callback
        loadCondition.open()
        startLoading()
    }

    @Throws(IOException::class)
    override fun maybeThrowPrepareError() {
        maybeThrowError()
        if (loadingFinished && !prepared) {
            throw ParserException.createForMalformedContainer(
                "Loading finished before preparation is complete.", /* cause= */ null,
            )
        }
    }

    override fun getTrackGroups(): TrackGroupArray {
        assertPrepared()
        return trackState!!.tracks
    }

    override fun selectTracks(
        selections: Array<ExoTrackSelection?>?,
        mayRetainStreamFlags: BooleanArray?,
        streams: Array<SampleStream?>?,
        streamResetFlags: BooleanArray?,
        positionUs: Long,
    ): Long {
        assertPrepared()
        val validSelections = selections!!
        val validStreams = streams!!
        val validRetain = mayRetainStreamFlags!!
        val validReset = streamResetFlags!!

        val state = trackState!!
        val tracks = state.tracks
        val trackEnabledStates = state.trackEnabledStates
        val oldEnabledTrackCount = enabledTrackCount

        for (i in validSelections.indices) {
            if (validStreams[i] != null && (validSelections[i] == null || !validRetain[i])) {
                val track = (validStreams[i] as SampleStreamImpl).track
                Assertions.checkState(trackEnabledStates[track])
                enabledTrackCount--
                trackEnabledStates[track] = false
                validStreams[i] = null
            }
        }

        var seekRequired = if (seenFirstTrackSelection) oldEnabledTrackCount == 0 else positionUs != 0L

        for (i in validSelections.indices) {
            if (validStreams[i] == null && validSelections[i] != null) {
                val selection = validSelections[i]!!
                Assertions.checkState(selection.length() == 1)
                Assertions.checkState(selection.getIndexInTrackGroup(0) == 0)
                val track = tracks.indexOf(selection.getTrackGroup()!!)
                Assertions.checkState(!trackEnabledStates[track])
                enabledTrackCount++
                trackEnabledStates[track] = true
                validStreams[i] = SampleStreamImpl(track)
                validReset[i] = true

                if (!seekRequired) {
                    val sampleQueue = sampleQueues[track]
                    seekRequired =
                        !sampleQueue.seekTo(positionUs, /* allowTimeBeyondBuffer= */ true) &&
                            sampleQueue.readIndex != 0
                }
            }
        }

        var targetPositionUs = positionUs
        if (enabledTrackCount == 0) {
            pendingDeferredRetry = false
            notifyDiscontinuity = false
            if (loader.isLoading) {
                for (sampleQueue in sampleQueues) {
                    sampleQueue.discardToEnd()
                }
                loader.cancelLoading()
            } else {
                for (sampleQueue in sampleQueues) {
                    sampleQueue.reset()
                }
            }
        } else if (seekRequired) {
            targetPositionUs = seekToUs(targetPositionUs)
            for (i in validStreams.indices) {
                if (validStreams[i] != null) {
                    validReset[i] = true
                }
            }
        }
        seenFirstTrackSelection = true
        return targetPositionUs
    }

    override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
        assertPrepared()
        if (isPendingReset()) {
            return
        }
        val trackEnabledStates = trackState!!.trackEnabledStates
        val trackCount = sampleQueues.size
        for (i in 0 until trackCount) {
            sampleQueues[i].discardTo(positionUs, toKeyframe, trackEnabledStates[i])
        }
    }

    override fun reevaluateBuffer(positionUs: Long) {
        // Do nothing.
    }

    override fun continueLoading(positionUs: Long): Boolean {
        if (loadingFinished ||
            loader.hasFatalError() ||
            pendingDeferredRetry ||
            (prepared && enabledTrackCount == 0)
        ) {
            return false
        }
        var continuedLoading = loadCondition.open()
        if (!loader.isLoading) {
            startLoading()
            continuedLoading = true
        }
        return continuedLoading
    }

    override fun isLoading(): Boolean {
        return loader.isLoading && loadCondition.isOpen
    }

    override fun getNextLoadPositionUs(): Long {
        return getBufferedPositionUs()
    }

    override fun readDiscontinuity(): Long {
        if (notifyDiscontinuity && (loadingFinished || getExtractedSamplesCount() > extractedSamplesCountAtStartOfLoad)) {
            notifyDiscontinuity = false
            return lastSeekPositionUs
        }
        return C.TIME_UNSET
    }

    override fun getBufferedPositionUs(): Long {
        assertPrepared()
        if (loadingFinished || enabledTrackCount == 0) {
            return C.TIME_END_OF_SOURCE
        } else if (isPendingReset()) {
            return pendingResetPositionUs
        }
        var largestQueuedTimestampUs = Long.MAX_VALUE
        if (haveAudioVideoTracks) {
            val trackCount = sampleQueues.size
            for (i in 0 until trackCount) {
                if (trackState!!.trackIsAudioVideoFlags[i] &&
                    trackState!!.trackEnabledStates[i] &&
                    !sampleQueues[i].isLastSampleQueued
                ) {
                    largestQueuedTimestampUs =
                        min(largestQueuedTimestampUs, sampleQueues[i].largestQueuedTimestampUs)
                }
            }
        }
        if (largestQueuedTimestampUs == Long.MAX_VALUE) {
            largestQueuedTimestampUs = getLargestQueuedTimestampUs(/* includeDisabledTracks= */ false)
        }
        return if (largestQueuedTimestampUs == Long.MIN_VALUE) lastSeekPositionUs else largestQueuedTimestampUs
    }

    override fun seekToUs(positionUs: Long): Long {
        assertPrepared()
        val trackIsAudioVideoFlags = trackState!!.trackIsAudioVideoFlags
        val targetPositionUs = if (seekMap!!.isSeekable()) positionUs else 0L

        notifyDiscontinuity = false
        lastSeekPositionUs = targetPositionUs
        if (isPendingReset()) {
            pendingResetPositionUs = targetPositionUs
            return targetPositionUs
        }

        if (dataType != C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE && seekInsideBufferUs(trackIsAudioVideoFlags, targetPositionUs)) {
            return targetPositionUs
        }

        pendingDeferredRetry = false
        pendingResetPositionUs = targetPositionUs
        loadingFinished = false
        if (loader.isLoading) {
            for (sampleQueue in sampleQueues) {
                sampleQueue.discardToEnd()
            }
            loader.cancelLoading()
        } else {
            loader.clearFatalError()
            for (sampleQueue in sampleQueues) {
                sampleQueue.reset()
            }
        }
        return targetPositionUs
    }

    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters?): Long {
        assertPrepared()
        if (!seekMap!!.isSeekable()) {
            return 0
        }
        val seekPoints = seekMap!!.getSeekPoints(positionUs)!!
        return seekParameters!!.resolveSeekPositionUs(
            positionUs, seekPoints.first!!.timeUs, seekPoints.second!!.timeUs,
        )
    }

    fun isReady(track: Int): Boolean {
        return !suppressRead() && sampleQueues[track].isReady(loadingFinished)
    }

    @Throws(IOException::class)
    fun maybeThrowError(sampleQueueIndex: Int) {
        sampleQueues[sampleQueueIndex].maybeThrowError()
        maybeThrowError()
    }

    @Throws(IOException::class)
    fun maybeThrowError() {
        loader.maybeThrowError(loadErrorHandlingPolicy.getMinimumLoadableRetryCount(dataType))
    }

    fun readData(
        sampleQueueIndex: Int,
        formatHolder: FormatHolder?,
        buffer: DecoderInputBuffer?,
        readFlags: Int,
    ): Int {
        if (suppressRead()) {
            return C.RESULT_NOTHING_READ
        }
        maybeNotifyDownstreamFormat(sampleQueueIndex)
        val result = sampleQueues[sampleQueueIndex].read(formatHolder!!, buffer!!, readFlags, loadingFinished)
        if (result == C.RESULT_NOTHING_READ) {
            maybeStartDeferredRetry(sampleQueueIndex)
        }
        return result
    }

    fun skipData(track: Int, positionUs: Long): Int {
        if (suppressRead()) {
            return 0
        }
        maybeNotifyDownstreamFormat(track)
        val sampleQueue = sampleQueues[track]
        val skipCount = sampleQueue.getSkipCount(positionUs, loadingFinished)
        sampleQueue.skip(skipCount)
        if (skipCount == 0) {
            maybeStartDeferredRetry(track)
        }
        return skipCount
    }

    private fun maybeNotifyDownstreamFormat(track: Int) {
        assertPrepared()
        val trackNotifiedDownstreamFormats = trackState!!.trackNotifiedDownstreamFormats
        if (!trackNotifiedDownstreamFormats[track]) {
            val trackFormat = trackState!!.tracks[track].getFormat(0)
            mediaSourceEventDispatcher.downstreamFormatChanged(
                MimeTypes.getTrackType(trackFormat.sampleMimeType),
                trackFormat,
                C.SELECTION_REASON_UNKNOWN,
                /* trackSelectionData= */ null,
                lastSeekPositionUs,
            )
            trackNotifiedDownstreamFormats[track] = true
        }
    }

    private fun maybeStartDeferredRetry(track: Int) {
        assertPrepared()
        val trackIsAudioVideoFlags = trackState!!.trackIsAudioVideoFlags
        if (!pendingDeferredRetry ||
            !trackIsAudioVideoFlags[track] ||
            sampleQueues[track].isReady(/* loadingFinished= */ false)
        ) {
            return
        }
        pendingResetPositionUs = 0
        pendingDeferredRetry = false
        notifyDiscontinuity = true
        lastSeekPositionUs = 0
        extractedSamplesCountAtStartOfLoad = 0
        for (sampleQueue in sampleQueues) {
            sampleQueue.reset()
        }
        callback!!.onContinueLoadingRequested(this)
    }

    private fun suppressRead(): Boolean {
        return notifyDiscontinuity || isPendingReset()
    }

    override fun onLoadCompleted(
        loadable: ExtractingLoadable,
        elapsedRealtimeMs: Long,
        loadDurationMs: Long,
    ) {
        if (durationUs == C.TIME_UNSET && seekMap != null) {
            val isSeekable = seekMap!!.isSeekable()
            val largestQueuedTimestampUs = getLargestQueuedTimestampUs(/* includeDisabledTracks= */ true)
            durationUs = if (largestQueuedTimestampUs == Long.MIN_VALUE) {
                0
            } else {
                largestQueuedTimestampUs + DEFAULT_LAST_SAMPLE_DURATION_US
            }
            listener.onSourceInfoRefreshed(durationUs, isSeekable, isLive)
        }
        val dataSource = loadable.dataSource
        val loadEventInfo =
            LoadEventInfo(
                loadable.loadTaskId,
                loadable.dataSpec,
                dataSource.lastOpenedUri,
                dataSource.lastResponseHeaders,
                elapsedRealtimeMs,
                loadDurationMs,
                dataSource.bytesRead,
            )
        loadErrorHandlingPolicy.onLoadTaskConcluded(loadable.loadTaskId)
        mediaSourceEventDispatcher.loadCompleted(
            loadEventInfo,
            C.DATA_TYPE_MEDIA,
            C.TRACK_TYPE_UNKNOWN,
            /* trackFormat= */ null,
            C.SELECTION_REASON_UNKNOWN,
            /* trackSelectionData= */ null,
            /* mediaStartTimeUs= */ loadable.seekTimeUs,
            durationUs,
        )
        loadingFinished = true
        callback!!.onContinueLoadingRequested(this)
    }

    override fun onLoadCanceled(
        loadable: ExtractingLoadable,
        elapsedRealtimeMs: Long,
        loadDurationMs: Long,
        released: Boolean,
    ) {
        val dataSource = loadable.dataSource
        val loadEventInfo =
            LoadEventInfo(
                loadable.loadTaskId,
                loadable.dataSpec,
                dataSource.lastOpenedUri,
                dataSource.lastResponseHeaders,
                elapsedRealtimeMs,
                loadDurationMs,
                dataSource.bytesRead,
            )
        loadErrorHandlingPolicy.onLoadTaskConcluded(loadable.loadTaskId)
        mediaSourceEventDispatcher.loadCanceled(
            loadEventInfo,
            C.DATA_TYPE_MEDIA,
            C.TRACK_TYPE_UNKNOWN,
            /* trackFormat= */ null,
            C.SELECTION_REASON_UNKNOWN,
            /* trackSelectionData= */ null,
            /* mediaStartTimeUs= */ loadable.seekTimeUs,
            durationUs,
        )
        if (!released) {
            for (sampleQueue in sampleQueues) {
                sampleQueue.reset()
            }
            if (enabledTrackCount > 0) {
                callback!!.onContinueLoadingRequested(this)
            }
        }
    }

    override fun onLoadError(
        loadable: ExtractingLoadable,
        elapsedRealtimeMs: Long,
        loadDurationMs: Long,
        error: IOException,
        errorCount: Int,
    ): Loader.LoadErrorAction {
        val dataSource = loadable.dataSource
        val loadEventInfo =
            LoadEventInfo(
                loadable.loadTaskId,
                loadable.dataSpec,
                dataSource.lastOpenedUri,
                dataSource.lastResponseHeaders,
                elapsedRealtimeMs,
                loadDurationMs,
                dataSource.bytesRead,
            )
        val mediaLoadData =
            MediaLoadData(
                C.DATA_TYPE_MEDIA,
                C.TRACK_TYPE_UNKNOWN,
                /* trackFormat= */ null,
                C.SELECTION_REASON_UNKNOWN,
                /* trackSelectionData= */ null,
                /* mediaStartTimeMs= */ Util.usToMs(loadable.seekTimeUs),
                Util.usToMs(durationUs),
            )
        val loadErrorAction: Loader.LoadErrorAction
        val retryDelayMs =
            loadErrorHandlingPolicy.getRetryDelayMsFor(
                LoadErrorInfo(loadEventInfo, mediaLoadData, error, errorCount),
            )
        if (retryDelayMs == C.TIME_UNSET) {
            loadErrorAction = Loader.DONT_RETRY_FATAL
        } else {
            val extractedSamplesCount = getExtractedSamplesCount()
            val madeProgress = extractedSamplesCount > extractedSamplesCountAtStartOfLoad
            loadErrorAction =
                if (configureRetry(loadable, extractedSamplesCount)) {
                    Loader.createRetryAction(/* resetErrorCount= */ madeProgress, retryDelayMs)
                } else {
                    Loader.DONT_RETRY
                }
        }

        val wasCanceled = !loadErrorAction.isRetry
        mediaSourceEventDispatcher.loadError(
            loadEventInfo,
            C.DATA_TYPE_MEDIA,
            C.TRACK_TYPE_UNKNOWN,
            /* trackFormat= */ null,
            C.SELECTION_REASON_UNKNOWN,
            /* trackSelectionData= */ null,
            /* mediaStartTimeUs= */ loadable.seekTimeUs,
            durationUs,
            error,
            wasCanceled,
        )
        if (wasCanceled) {
            loadErrorHandlingPolicy.onLoadTaskConcluded(loadable.loadTaskId)
        }
        return loadErrorAction
    }

    override fun track(id: Int, type: Int): TrackOutput {
        return prepareTrackOutput(TrackId(id, /* isIcyTrack= */ false))
    }

    override fun endTracks() {
        sampleQueuesBuilt = true
        handler.post(maybeFinishPrepareRunnable)
    }

    override fun seekMap(seekMap: SeekMap?) {
        handler.post { setSeekMap(seekMap!!) }
    }

    fun icyTrack(): TrackOutput {
        return prepareTrackOutput(TrackId(0, /* isIcyTrack= */ true))
    }

    override fun onUpstreamFormatChanged(format: Format) {
        handler.post(maybeFinishPrepareRunnable)
    }

    private fun onLengthKnown() {
        handler.post { isLengthKnown = true }
    }

    private fun prepareTrackOutput(id: TrackId): TrackOutput {
        val trackCount = sampleQueues.size
        for (i in 0 until trackCount) {
            if (id == sampleQueueTrackIds[i]) {
                return sampleQueues[i]
            }
        }
        val trackOutput = SampleQueue.createWithDrm(allocator, drmSessionManager, drmEventDispatcher)
        trackOutput.setUpstreamFormatChangeListener(this)
        @Suppress("UNCHECKED_CAST")
        val newTrackIds = Arrays.copyOf(sampleQueueTrackIds, trackCount + 1) as Array<TrackId>
        newTrackIds[trackCount] = id
        sampleQueueTrackIds = newTrackIds
        @Suppress("UNCHECKED_CAST")
        val newSampleQueues = Arrays.copyOf(sampleQueues, trackCount + 1) as Array<SampleQueue>
        newSampleQueues[trackCount] = trackOutput
        sampleQueues = newSampleQueues
        return trackOutput
    }

    private fun setSeekMap(seekMap: SeekMap) {
        this.seekMap = if (icyHeaders == null) seekMap else SeekMap.Unseekable(/* durationUs= */ C.TIME_UNSET)
        durationUs = seekMap.getDurationUs()
        isLive = !isLengthKnown && seekMap.getDurationUs() == C.TIME_UNSET
        dataType = if (isLive) C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE else C.DATA_TYPE_MEDIA
        listener.onSourceInfoRefreshed(durationUs, seekMap.isSeekable(), isLive)
        if (!prepared) {
            maybeFinishPrepare()
        }
    }

    private fun maybeFinishPrepare() {
        if (released || prepared || !sampleQueuesBuilt || seekMap == null) {
            return
        }
        for (sampleQueue in sampleQueues) {
            if (sampleQueue.upstreamFormat == null) {
                return
            }
        }
        loadCondition.close()
        val trackCount = sampleQueues.size
        val trackArray = arrayOfNulls<TrackGroup>(trackCount)
        val trackIsAudioVideoFlags = BooleanArray(trackCount)
        for (i in 0 until trackCount) {
            var trackFormat = sampleQueues[i].upstreamFormat!!
            val mimeType = trackFormat.sampleMimeType
            val isAudio = MimeTypes.isAudio(mimeType)
            val isAudioVideo = isAudio || MimeTypes.isVideo(mimeType)
            trackIsAudioVideoFlags[i] = isAudioVideo
            haveAudioVideoTracks = haveAudioVideoTracks or isAudioVideo
            val localIcyHeaders = icyHeaders
            if (localIcyHeaders != null) {
                if (isAudio || sampleQueueTrackIds[i].isIcyTrack) {
                    var metadata = trackFormat.metadata
                    metadata = metadata?.copyWithAppendedEntries(localIcyHeaders) ?: Metadata(localIcyHeaders)
                    trackFormat = trackFormat.buildUpon().setMetadata(metadata).build()
                }
                if (isAudio &&
                    trackFormat.averageBitrate == Format.NO_VALUE &&
                    trackFormat.peakBitrate == Format.NO_VALUE &&
                    localIcyHeaders.bitrate != Format.NO_VALUE
                ) {
                    trackFormat = trackFormat.buildUpon().setAverageBitrate(localIcyHeaders.bitrate).build()
                }
            }
            trackFormat = trackFormat.copyWithCryptoType(drmSessionManager.getCryptoType(trackFormat))
            trackArray[i] = TrackGroup(/* id= */ i.toString(), trackFormat)
        }
        @Suppress("UNCHECKED_CAST")
        trackState = TrackState(TrackGroupArray(*(trackArray as Array<TrackGroup>)), trackIsAudioVideoFlags)
        prepared = true
        callback!!.onPrepared(this)
    }

    private fun startLoading() {
        val loadable =
            ExtractingLoadable(
                uri, dataSource, progressiveMediaExtractor, /* extractorOutput= */ this, loadCondition,
            )
        if (prepared) {
            Assertions.checkState(isPendingReset())
            if (durationUs != C.TIME_UNSET && pendingResetPositionUs > durationUs) {
                loadingFinished = true
                pendingResetPositionUs = C.TIME_UNSET
                return
            }
            loadable.setLoadPosition(
                seekMap!!.getSeekPoints(pendingResetPositionUs)!!.first!!.position,
                pendingResetPositionUs,
            )
            for (sampleQueue in sampleQueues) {
                sampleQueue.setStartTimeUs(pendingResetPositionUs)
            }
            pendingResetPositionUs = C.TIME_UNSET
        }
        extractedSamplesCountAtStartOfLoad = getExtractedSamplesCount()
        val elapsedRealtimeMs =
            loader.startLoading(
                loadable, this, loadErrorHandlingPolicy.getMinimumLoadableRetryCount(dataType),
            )
        val dataSpec = loadable.dataSpec
        mediaSourceEventDispatcher.loadStarted(
            LoadEventInfo(loadable.loadTaskId, dataSpec, elapsedRealtimeMs),
            C.DATA_TYPE_MEDIA,
            C.TRACK_TYPE_UNKNOWN,
            /* trackFormat= */ null,
            C.SELECTION_REASON_UNKNOWN,
            /* trackSelectionData= */ null,
            /* mediaStartTimeUs= */ loadable.seekTimeUs,
            durationUs,
        )
    }

    private fun configureRetry(loadable: ExtractingLoadable, currentExtractedSampleCount: Int): Boolean {
        return if (isLengthKnown || (seekMap != null && seekMap!!.getDurationUs() != C.TIME_UNSET)) {
            extractedSamplesCountAtStartOfLoad = currentExtractedSampleCount
            true
        } else if (prepared && !suppressRead()) {
            pendingDeferredRetry = true
            false
        } else {
            notifyDiscontinuity = prepared
            lastSeekPositionUs = 0
            extractedSamplesCountAtStartOfLoad = 0
            for (sampleQueue in sampleQueues) {
                sampleQueue.reset()
            }
            loadable.setLoadPosition(0, 0)
            true
        }
    }

    private fun seekInsideBufferUs(trackIsAudioVideoFlags: BooleanArray, positionUs: Long): Boolean {
        val trackCount = sampleQueues.size
        for (i in 0 until trackCount) {
            val sampleQueue = sampleQueues[i]
            val seekInsideQueue = sampleQueue.seekTo(positionUs, /* allowTimeBeyondBuffer= */ false)
            if (!seekInsideQueue && (trackIsAudioVideoFlags[i] || !haveAudioVideoTracks)) {
                return false
            }
        }
        return true
    }

    private fun getExtractedSamplesCount(): Int {
        var extractedSamplesCount = 0
        for (sampleQueue in sampleQueues) {
            extractedSamplesCount += sampleQueue.writeIndex
        }
        return extractedSamplesCount
    }

    private fun getLargestQueuedTimestampUs(includeDisabledTracks: Boolean): Long {
        var largestQueuedTimestampUs = Long.MIN_VALUE
        for (i in sampleQueues.indices) {
            if (includeDisabledTracks || trackState!!.trackEnabledStates[i]) {
                largestQueuedTimestampUs =
                    max(largestQueuedTimestampUs, sampleQueues[i].largestQueuedTimestampUs)
            }
        }
        return largestQueuedTimestampUs
    }

    private fun isPendingReset(): Boolean {
        return pendingResetPositionUs != C.TIME_UNSET
    }

    private fun assertPrepared() {
        Assertions.checkState(prepared)
        Assertions.checkNotNull(trackState)
        Assertions.checkNotNull(seekMap)
    }

    private inner class SampleStreamImpl(val track: Int) : SampleStream {

        override fun isReady(): Boolean {
            return this@ProgressiveMediaPeriod.isReady(track)
        }

        @Throws(IOException::class)
        override fun maybeThrowError() {
            this@ProgressiveMediaPeriod.maybeThrowError(track)
        }

        override fun readData(
            formatHolder: FormatHolder?,
            buffer: DecoderInputBuffer?,
            readFlags: Int,
        ): Int {
            return this@ProgressiveMediaPeriod.readData(track, formatHolder, buffer, readFlags)
        }

        override fun skipData(positionUs: Long): Int {
            return this@ProgressiveMediaPeriod.skipData(track, positionUs)
        }
    }

    internal inner class ExtractingLoadable(
        private val uri: Uri,
        dataSource: DataSource,
        private val progressiveMediaExtractor: ProgressiveMediaExtractor,
        private val extractorOutput: ExtractorOutput,
        private val loadCondition: ConditionVariable,
    ) : Loader.Loadable, IcyDataSource.Listener {

        @JvmField val loadTaskId: Long = LoadEventInfo.getNewId()
        @JvmField val dataSource: StatsDataSource = StatsDataSource(dataSource)
        private val positionHolder: PositionHolder = PositionHolder()

        @Volatile
        private var loadCanceled: Boolean = false

        private var pendingExtractorSeek: Boolean = true
        @JvmField var seekTimeUs: Long = 0
        @JvmField var dataSpec: DataSpec = buildDataSpec(/* position= */ 0)
        private var icyTrackOutput: TrackOutput? = null
        private var seenIcyMetadata: Boolean = false

        override fun cancelLoad() {
            loadCanceled = true
        }

        @Throws(IOException::class)
        override fun load() {
            var result = Extractor.RESULT_CONTINUE
            while (result == Extractor.RESULT_CONTINUE && !loadCanceled) {
                try {
                    var position = positionHolder.position
                    dataSpec = buildDataSpec(position)
                    var length = dataSource.open(dataSpec)
                    if (length != C.LENGTH_UNSET.toLong()) {
                        length += position
                        onLengthKnown()
                    }
                    icyHeaders = IcyHeaders.parse(dataSource.lastResponseHeaders)
                    var extractorDataSource: DataSource = dataSource
                    if (icyHeaders != null && icyHeaders!!.metadataInterval != C.LENGTH_UNSET) {
                        extractorDataSource = IcyDataSource(dataSource, icyHeaders!!.metadataInterval, this)
                        icyTrackOutput = icyTrack()
                        icyTrackOutput!!.format(ICY_FORMAT)
                    }
                    @Suppress("UNCHECKED_CAST")
                    progressiveMediaExtractor.init(
                        extractorDataSource,
                        uri,
                        dataSource.lastResponseHeaders as Map<String?, List<String?>?>?,
                        position,
                        length,
                        extractorOutput,
                    )

                    if (icyHeaders != null) {
                        progressiveMediaExtractor.disableSeekingOnMp3Streams()
                    }

                    if (pendingExtractorSeek) {
                        progressiveMediaExtractor.seek(position, seekTimeUs)
                        pendingExtractorSeek = false
                    }
                    while (result == Extractor.RESULT_CONTINUE && !loadCanceled) {
                        try {
                            loadCondition.block()
                        } catch (e: InterruptedException) {
                            throw InterruptedIOException()
                        }
                        result = progressiveMediaExtractor.read(positionHolder)
                        val currentInputPosition = progressiveMediaExtractor.getCurrentInputPosition()
                        if (currentInputPosition > position + continueLoadingCheckIntervalBytes) {
                            position = currentInputPosition
                            loadCondition.close()
                            handler.post(onContinueLoadingRequestedRunnable)
                        }
                    }
                } finally {
                    if (result == Extractor.RESULT_SEEK) {
                        result = Extractor.RESULT_CONTINUE
                    } else if (progressiveMediaExtractor.getCurrentInputPosition() != C.POSITION_UNSET.toLong()) {
                        positionHolder.position = progressiveMediaExtractor.getCurrentInputPosition()
                    }
                    DataSourceUtil.closeQuietly(dataSource)
                }
            }
        }

        override fun onIcyMetadata(metadata: ParsableByteArray) {
            val timeUs =
                if (!seenIcyMetadata) {
                    seekTimeUs
                } else {
                    max(getLargestQueuedTimestampUs(/* includeDisabledTracks= */ true), seekTimeUs)
                }
            val length = metadata.bytesLeft()
            val output = icyTrackOutput!!
            output.sampleData(metadata, length)
            output.sampleMetadata(
                timeUs, C.BUFFER_FLAG_KEY_FRAME, length, /* offset= */ 0, /* cryptoData= */ null,
            )
            seenIcyMetadata = true
        }

        private fun buildDataSpec(position: Long): DataSpec {
            return DataSpec.Builder()
                .setUri(uri)
                .setPosition(position)
                .setKey(customCacheKey)
                .setFlags(
                    DataSpec.FLAG_DONT_CACHE_IF_LENGTH_UNKNOWN or DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION,
                )
                .setHttpRequestHeaders(ICY_METADATA_HEADERS)
                .build()
        }

        fun setLoadPosition(position: Long, timeUs: Long) {
            positionHolder.position = position
            seekTimeUs = timeUs
            pendingExtractorSeek = true
            seenIcyMetadata = false
        }
    }

    private class TrackState(
        @JvmField val tracks: TrackGroupArray,
        @JvmField val trackIsAudioVideoFlags: BooleanArray,
    ) {
        @JvmField val trackEnabledStates: BooleanArray = BooleanArray(tracks.length)
        @JvmField val trackNotifiedDownstreamFormats: BooleanArray = BooleanArray(tracks.length)
    }

    private class TrackId(
        @JvmField val id: Int,
        @JvmField val isIcyTrack: Boolean,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) {
                return true
            }
            if (other !is TrackId) {
                return false
            }
            return id == other.id && isIcyTrack == other.isIcyTrack
        }

        override fun hashCode(): Int {
            return 31 * id + if (isIcyTrack) 1 else 0
        }
    }

    companion object {
        private const val DEFAULT_LAST_SAMPLE_DURATION_US: Long = 10_000

        private val ICY_METADATA_HEADERS: Map<String, String> = createIcyMetadataHeaders()

        private val ICY_FORMAT: Format =
            Format.Builder().setId("icy").setSampleMimeType(MimeTypes.APPLICATION_ICY).build()

        private fun createIcyMetadataHeaders(): Map<String, String> {
            val headers = HashMap<String, String>()
            headers[IcyHeaders.REQUEST_HEADER_ENABLE_METADATA_NAME] =
                IcyHeaders.REQUEST_HEADER_ENABLE_METADATA_VALUE
            return Collections.unmodifiableMap(headers)
        }
    }
}
