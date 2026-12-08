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
package com.google.android.exoplayer2.source.chunk

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.FormatHolder
import com.google.android.exoplayer2.SeekParameters
import com.google.android.exoplayer2.decoder.DecoderInputBuffer
import com.google.android.exoplayer2.drm.DrmSessionEventListener
import com.google.android.exoplayer2.drm.DrmSessionManager
import com.google.android.exoplayer2.source.LoadEventInfo
import com.google.android.exoplayer2.source.MediaLoadData
import com.google.android.exoplayer2.source.MediaSourceEventListener
import com.google.android.exoplayer2.source.SampleQueue
import com.google.android.exoplayer2.source.SampleStream
import com.google.android.exoplayer2.source.SequenceableLoader
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import com.google.android.exoplayer2.upstream.Loader
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.Util
import java.io.IOException
import java.util.ArrayList
import java.util.Collections
import kotlin.math.max
import kotlin.math.min

/**
 * A [SampleStream] that loads media in [Chunk]s, obtained from a [ChunkSource].
 * May also be configured to expose additional embedded [SampleStream]s.
 */
open class ChunkSampleStream<T : ChunkSource>(
    @JvmField val primaryTrackType: Int,
    embeddedTrackTypes: IntArray?,
    embeddedTrackFormats: Array<Format>?,
    @JvmField val chunkSource: T,
    private val callback: SequenceableLoader.Callback<ChunkSampleStream<T>>,
    allocator: Allocator,
    positionUs: Long,
    drmSessionManager: DrmSessionManager,
    drmEventDispatcher: DrmSessionEventListener.EventDispatcher,
    private val loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
    private val mediaSourceEventDispatcher: MediaSourceEventListener.EventDispatcher,
) : SampleStream,
    SequenceableLoader,
    Loader.Callback<Chunk>,
    Loader.ReleaseCallback {

    /** A callback to be notified when a sample stream has finished being released. */
    fun interface ReleaseCallback<T : ChunkSource> {
        /**
         * Called when the [ChunkSampleStream] has finished being released.
         *
         * @param chunkSampleStream The released sample stream.
         */
        fun onSampleStreamReleased(chunkSampleStream: ChunkSampleStream<T>)
    }

    private companion object {
        private const val TAG = "ChunkSampleStream"
    }

    private val embeddedTrackTypes: IntArray = embeddedTrackTypes ?: intArrayOf()
    private val embeddedTrackFormats: Array<Format> = embeddedTrackFormats ?: arrayOf()
    private val embeddedTracksSelected: BooleanArray
    private val loader: Loader = Loader("ChunkSampleStream")
    private val nextChunkHolder: ChunkHolder = ChunkHolder()
    private val mediaChunks: ArrayList<BaseMediaChunk> = ArrayList()
    private val readOnlyMediaChunks: List<BaseMediaChunk> = Collections.unmodifiableList(mediaChunks)
    private val primarySampleQueue: SampleQueue
    private val embeddedSampleQueues: Array<SampleQueue>
    private val chunkOutput: BaseMediaChunkOutput

    private var loadingChunk: Chunk? = null
    private var primaryDownstreamTrackFormat: Format? = null
    private var releaseCallback: ReleaseCallback<T>? = null
    private var pendingResetPositionUs: Long = positionUs
    private var lastSeekPositionUs: Long = positionUs
    private var nextNotifyPrimaryFormatMediaChunkIndex: Int = 0
    private var canceledMediaChunk: BaseMediaChunk? = null

    @JvmField internal var loadingFinished: Boolean = false

    init {
        val embeddedTrackCount = this.embeddedTrackTypes.size
        embeddedSampleQueues = Array(embeddedTrackCount) { SampleQueue.createWithoutDrm(allocator) }
        embeddedTracksSelected = BooleanArray(embeddedTrackCount)
        val trackTypes = IntArray(1 + embeddedTrackCount)
        val sampleQueues = Array(1 + embeddedTrackCount) { index ->
            if (index == 0) {
                SampleQueue.createWithDrm(allocator, drmSessionManager, drmEventDispatcher)
            } else {
                embeddedSampleQueues[index - 1]
            }
        }

        primarySampleQueue = sampleQueues[0]
        trackTypes[0] = primaryTrackType
        for (i in 0 until embeddedTrackCount) {
            trackTypes[i + 1] = this.embeddedTrackTypes[i]
        }

        chunkOutput = BaseMediaChunkOutput(trackTypes, sampleQueues)
    }

    /**
     * Discards buffered media up to the specified position.
     *
     * @param positionUs The position to discard up to, in microseconds.
     * @param toKeyframe If true then for each track discards samples up to the keyframe before or at
     *     the specified position, rather than any sample before or at that position.
     */
    fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
        if (isPendingReset) {
            return
        }
        val oldFirstSampleIndex = primarySampleQueue.getFirstIndex()
        primarySampleQueue.discardTo(positionUs, toKeyframe, true)
        val newFirstSampleIndex = primarySampleQueue.getFirstIndex()
        if (newFirstSampleIndex > oldFirstSampleIndex) {
            val discardToUs = primarySampleQueue.getFirstTimestampUs()
            for (i in embeddedSampleQueues.indices) {
                embeddedSampleQueues[i].discardTo(discardToUs, toKeyframe, embeddedTracksSelected[i])
            }
        }
        discardDownstreamMediaChunks(newFirstSampleIndex)
    }

    /**
     * Selects the embedded track, returning a new [EmbeddedSampleStream] from which the track's
     * samples can be consumed. [EmbeddedSampleStream.release] must be called on the returned
     * stream when the track is no longer required, and before calling this method again to obtain
     * another stream for the same track.
     *
     * @param positionUs The current playback position in microseconds.
     * @param trackType The type of the embedded track to enable.
     * @return The [EmbeddedSampleStream] for the embedded track.
     */
    fun selectEmbeddedTrack(positionUs: Long, trackType: Int): EmbeddedSampleStream {
        for (i in embeddedSampleQueues.indices) {
            if (embeddedTrackTypes[i] == trackType) {
                Assertions.checkState(!embeddedTracksSelected[i])
                embeddedTracksSelected[i] = true
                embeddedSampleQueues[i].seekTo(positionUs, /* allowTimeBeyondBuffer= */ true)
                return EmbeddedSampleStream(this, embeddedSampleQueues[i], i)
            }
        }
        // Should never happen.
        throw IllegalStateException()
    }

    /**
     * Returns an estimate of the position up to which data is buffered.
     *
     * @return An estimate of the absolute position in microseconds up to which data is buffered, or
     *     [C.TIME_END_OF_SOURCE] if the track is fully buffered.
     */
    override fun getBufferedPositionUs(): Long {
        if (loadingFinished) {
            return C.TIME_END_OF_SOURCE
        } else if (isPendingReset) {
            return pendingResetPositionUs
        } else {
            var bufferedPositionUs = lastSeekPositionUs
            val lastMediaChunk = lastMediaChunk
            val lastCompletedMediaChunk =
                if (lastMediaChunk.isLoadCompleted) {
                    lastMediaChunk
                } else if (mediaChunks.size > 1) {
                    mediaChunks[mediaChunks.size - 2]
                } else {
                    null
                }
            if (lastCompletedMediaChunk != null) {
                bufferedPositionUs = max(bufferedPositionUs, lastCompletedMediaChunk.endTimeUs)
            }
            return max(bufferedPositionUs, primarySampleQueue.getLargestQueuedTimestampUs())
        }
    }

    /**
     * Adjusts a seek position given the specified [SeekParameters]. Chunk boundaries are used
     * as sync points.
     *
     * @param positionUs The seek position in microseconds.
     * @param seekParameters Parameters that control how the seek is performed.
     * @return The adjusted seek position, in microseconds.
     */
    fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long {
        return chunkSource.getAdjustedSeekPositionUs(positionUs, seekParameters)
    }

    /**
     * Seeks to the specified position in microseconds.
     *
     * @param positionUs The seek position in microseconds.
     */
    fun seekToUs(positionUs: Long) {
        lastSeekPositionUs = positionUs
        if (isPendingReset) {
            // A reset is already pending. We only need to update its position.
            pendingResetPositionUs = positionUs
            return
        }

        // Detect whether the seek is to the start of a chunk that's at least partially buffered.
        var seekToMediaChunk: BaseMediaChunk? = null
        for (i in mediaChunks.indices) {
            val mediaChunk = mediaChunks[i]
            val mediaChunkStartTimeUs = mediaChunk.startTimeUs
            if (mediaChunkStartTimeUs == positionUs && mediaChunk.clippedStartTimeUs == C.TIME_UNSET) {
                seekToMediaChunk = mediaChunk
                break
            } else if (mediaChunkStartTimeUs > positionUs) {
                // We're not going to find a chunk with a matching start time.
                break
            }
        }

        // See if we can seek inside the primary sample queue.
        val seekInsideBuffer =
            if (seekToMediaChunk != null) {
                // When seeking to the start of a chunk we use the index of the first sample in the chunk
                // rather than the seek position. This ensures we seek to the keyframe at the start of the
                // chunk even if its timestamp is slightly earlier than the advertised chunk start time.
                primarySampleQueue.seekTo(seekToMediaChunk.getFirstSampleIndex(0))
            } else {
                primarySampleQueue.seekTo(
                    positionUs, /* allowTimeBeyondBuffer= */ positionUs < getNextLoadPositionUs()
                )
            }

        if (seekInsideBuffer) {
            // We can seek inside the buffer.
            nextNotifyPrimaryFormatMediaChunkIndex =
                primarySampleIndexToMediaChunkIndex(
                    primarySampleQueue.getReadIndex(), /* minChunkIndex= */ 0
                )
            // Seek the embedded sample queues.
            for (embeddedSampleQueue in embeddedSampleQueues) {
                embeddedSampleQueue.seekTo(positionUs, /* allowTimeBeyondBuffer= */ true)
            }
        } else {
            // We can't seek inside the buffer, and so need to reset.
            pendingResetPositionUs = positionUs
            loadingFinished = false
            mediaChunks.clear()
            nextNotifyPrimaryFormatMediaChunkIndex = 0
            if (loader.isLoading) {
                // Discard as much as we can synchronously.
                primarySampleQueue.discardToEnd()
                for (embeddedSampleQueue in embeddedSampleQueues) {
                    embeddedSampleQueue.discardToEnd()
                }
                loader.cancelLoading()
            } else {
                loader.clearFatalError()
                resetSampleQueues()
            }
        }
    }

    /**
     * Releases the stream.
     *
     * <p>This method should be called when the stream is no longer required. Either this method or
     * [release] can be used to release this stream.
     *
     * @param callback An optional callback to be called on the loading thread once the loader has
     *     been released.
     */
    @JvmOverloads
    fun release(callback: ReleaseCallback<T>? = null) {
        this.releaseCallback = callback
        // Discard as much as we can synchronously.
        primarySampleQueue.preRelease()
        for (embeddedSampleQueue in embeddedSampleQueues) {
            embeddedSampleQueue.preRelease()
        }
        loader.release(this)
    }

    override fun onLoaderReleased() {
        primarySampleQueue.release()
        for (embeddedSampleQueue in embeddedSampleQueues) {
            embeddedSampleQueue.release()
        }
        chunkSource.release()
        releaseCallback?.onSampleStreamReleased(this)
    }

    // SampleStream implementation.

    override fun isReady(): Boolean {
        return !isPendingReset && primarySampleQueue.isReady(loadingFinished)
    }

    @Throws(IOException::class)
    override fun maybeThrowError() {
        loader.maybeThrowError()
        primarySampleQueue.maybeThrowError()
        if (!loader.isLoading) {
            chunkSource.maybeThrowError()
        }
    }

    override fun readData(
        formatHolder: FormatHolder?,
        buffer: DecoderInputBuffer?,
        readFlags: Int
    ): Int {
        if (isPendingReset) {
            return C.RESULT_NOTHING_READ
        }
        val canceledChunk = canceledMediaChunk
        if (canceledChunk != null &&
            canceledChunk.getFirstSampleIndex(/* trackIndex= */ 0) <= primarySampleQueue.getReadIndex()
        ) {
            // Don't read into chunk that's going to be discarded.
            // TODO: Support splicing to allow this. See [internal b/161130873].
            return C.RESULT_NOTHING_READ
        }
        maybeNotifyPrimaryTrackFormatChanged()

        return primarySampleQueue.read(formatHolder!!, buffer!!, readFlags, loadingFinished)
    }

    override fun skipData(positionUs: Long): Int {
        if (isPendingReset) {
            return 0
        }
        var skipCount = primarySampleQueue.getSkipCount(positionUs, loadingFinished)
        val canceledChunk = canceledMediaChunk
        if (canceledChunk != null) {
            // Don't skip into chunk that's going to be discarded.
            // TODO: Support splicing to allow this. See [internal b/161130873].
            val maxSkipCount =
                canceledChunk.getFirstSampleIndex(/* trackIndex= */ 0) - primarySampleQueue.getReadIndex()
            skipCount = min(skipCount, maxSkipCount)
        }
        primarySampleQueue.skip(skipCount)
        maybeNotifyPrimaryTrackFormatChanged()
        return skipCount
    }

    // Loader.Callback implementation.

    override fun onLoadCompleted(loadable: Chunk, elapsedRealtimeMs: Long, loadDurationMs: Long) {
        loadingChunk = null
        chunkSource.onChunkLoadCompleted(loadable)
        val loadEventInfo =
            LoadEventInfo(
                loadable.loadTaskId,
                loadable.dataSpec,
                loadable.uri!!,
                loadable.responseHeaders,
                elapsedRealtimeMs,
                loadDurationMs,
                loadable.bytesLoaded()
            )
        loadErrorHandlingPolicy.onLoadTaskConcluded(loadable.loadTaskId)
        mediaSourceEventDispatcher.loadCompleted(
            loadEventInfo,
            loadable.type,
            primaryTrackType,
            loadable.trackFormat,
            loadable.trackSelectionReason,
            loadable.trackSelectionData,
            loadable.startTimeUs,
            loadable.endTimeUs
        )
        callback.onContinueLoadingRequested(this)
    }

    override fun onLoadCanceled(
        loadable: Chunk,
        elapsedRealtimeMs: Long,
        loadDurationMs: Long,
        released: Boolean
    ) {
        loadingChunk = null
        canceledMediaChunk = null
        val loadEventInfo =
            LoadEventInfo(
                loadable.loadTaskId,
                loadable.dataSpec,
                loadable.uri!!,
                loadable.responseHeaders,
                elapsedRealtimeMs,
                loadDurationMs,
                loadable.bytesLoaded()
            )
        loadErrorHandlingPolicy.onLoadTaskConcluded(loadable.loadTaskId)
        mediaSourceEventDispatcher.loadCanceled(
            loadEventInfo,
            loadable.type,
            primaryTrackType,
            loadable.trackFormat,
            loadable.trackSelectionReason,
            loadable.trackSelectionData,
            loadable.startTimeUs,
            loadable.endTimeUs
        )
        if (!released) {
            if (isPendingReset) {
                resetSampleQueues()
            } else if (isMediaChunk(loadable)) {
                // TODO: Support splicing to keep data from canceled chunk. See [internal b/161130873].
                discardUpstreamMediaChunksFromIndex(mediaChunks.size - 1)
                if (mediaChunks.isEmpty()) {
                    pendingResetPositionUs = lastSeekPositionUs
                }
            }
            callback.onContinueLoadingRequested(this)
        }
    }

    override fun onLoadError(
        loadable: Chunk,
        elapsedRealtimeMs: Long,
        loadDurationMs: Long,
        error: IOException,
        errorCount: Int
    ): Loader.LoadErrorAction {
        val bytesLoaded = loadable.bytesLoaded()
        val isMediaChunk = isMediaChunk(loadable)
        val lastChunkIndex = mediaChunks.size - 1
        val cancelable =
            bytesLoaded == 0L || !isMediaChunk || !haveReadFromMediaChunk(lastChunkIndex)
        val loadEventInfo =
            LoadEventInfo(
                loadable.loadTaskId,
                loadable.dataSpec,
                loadable.uri!!,
                loadable.responseHeaders,
                elapsedRealtimeMs,
                loadDurationMs,
                bytesLoaded
            )
        val mediaLoadData =
            MediaLoadData(
                loadable.type,
                primaryTrackType,
                loadable.trackFormat,
                loadable.trackSelectionReason,
                loadable.trackSelectionData,
                Util.usToMs(loadable.startTimeUs),
                Util.usToMs(loadable.endTimeUs)
            )
        val loadErrorInfo = LoadErrorInfo(loadEventInfo, mediaLoadData, error, errorCount)

        var loadErrorAction: Loader.LoadErrorAction? = null
        if (chunkSource.onChunkLoadError(
                loadable, cancelable, loadErrorInfo, loadErrorHandlingPolicy
            )
        ) {
            if (cancelable) {
                loadErrorAction = Loader.DONT_RETRY
                if (isMediaChunk) {
                    val removed = discardUpstreamMediaChunksFromIndex(lastChunkIndex)
                    Assertions.checkState(removed === loadable)
                    if (mediaChunks.isEmpty()) {
                        pendingResetPositionUs = lastSeekPositionUs
                    }
                }
            } else {
                Log.w(TAG, "Ignoring attempt to cancel non-cancelable load.")
            }
        }

        if (loadErrorAction == null) {
            // The load was not cancelled. Either the load must be retried or the error propagated.
            val retryDelayMs = loadErrorHandlingPolicy.getRetryDelayMsFor(loadErrorInfo)
            loadErrorAction =
                if (retryDelayMs != C.TIME_UNSET) {
                    Loader.createRetryAction(/* resetErrorCount= */ false, retryDelayMs)
                } else {
                    Loader.DONT_RETRY_FATAL
                }
        }

        val canceled = !loadErrorAction.isRetry
        mediaSourceEventDispatcher.loadError(
            loadEventInfo,
            loadable.type,
            primaryTrackType,
            loadable.trackFormat,
            loadable.trackSelectionReason,
            loadable.trackSelectionData,
            loadable.startTimeUs,
            loadable.endTimeUs,
            error,
            canceled
        )
        if (canceled) {
            loadingChunk = null
            loadErrorHandlingPolicy.onLoadTaskConcluded(loadable.loadTaskId)
            callback.onContinueLoadingRequested(this)
        }
        return loadErrorAction
    }

    // SequenceableLoader implementation

    override fun continueLoading(positionUs: Long): Boolean {
        if (loadingFinished || loader.isLoading || loader.hasFatalError()) {
            return false
        }

        val pendingReset = isPendingReset
        val chunkQueue: List<BaseMediaChunk>
        val loadPositionUs: Long
        if (pendingReset) {
            chunkQueue = emptyList()
            loadPositionUs = pendingResetPositionUs
        } else {
            chunkQueue = readOnlyMediaChunks
            loadPositionUs = lastMediaChunk.endTimeUs
        }
        chunkSource.getNextChunk(positionUs, loadPositionUs, chunkQueue, nextChunkHolder)
        val endOfStream = nextChunkHolder.endOfStream
        val loadable = nextChunkHolder.chunk
        nextChunkHolder.clear()

        if (endOfStream) {
            pendingResetPositionUs = C.TIME_UNSET
            loadingFinished = true
            return true
        }

        if (loadable == null) {
            return false
        }

        loadingChunk = loadable
        if (isMediaChunk(loadable)) {
            val mediaChunk = loadable as BaseMediaChunk
            if (pendingReset) {
                // Only set the queue start times if we're not seeking to a chunk boundary. If we are
                // seeking to a chunk boundary then we want the queue to pass through all of the samples in
                // the chunk. Doing this ensures we'll always output the keyframe at the start of the chunk,
                // even if its timestamp is slightly earlier than the advertised chunk start time.
                if (mediaChunk.startTimeUs != pendingResetPositionUs) {
                    primarySampleQueue.setStartTimeUs(pendingResetPositionUs)
                    for (embeddedSampleQueue in embeddedSampleQueues) {
                        embeddedSampleQueue.setStartTimeUs(pendingResetPositionUs)
                    }
                }
                pendingResetPositionUs = C.TIME_UNSET
            }
            mediaChunk.init(chunkOutput)
            mediaChunks.add(mediaChunk)
        } else if (loadable is InitializationChunk) {
            loadable.init(chunkOutput)
        }
        val elapsedRealtimeMs =
            loader.startLoading(
                loadable, this, loadErrorHandlingPolicy.getMinimumLoadableRetryCount(loadable.type)
            )
        mediaSourceEventDispatcher.loadStarted(
            LoadEventInfo(loadable.loadTaskId, loadable.dataSpec, elapsedRealtimeMs),
            loadable.type,
            primaryTrackType,
            loadable.trackFormat,
            loadable.trackSelectionReason,
            loadable.trackSelectionData,
            loadable.startTimeUs,
            loadable.endTimeUs
        )
        return true
    }

    override fun isLoading(): Boolean {
        return loader.isLoading
    }

    override fun getNextLoadPositionUs(): Long {
        return if (isPendingReset) {
            pendingResetPositionUs
        } else {
            if (loadingFinished) C.TIME_END_OF_SOURCE else lastMediaChunk.endTimeUs
        }
    }

    override fun reevaluateBuffer(positionUs: Long) {
        if (loader.hasFatalError() || isPendingReset) {
            return
        }

        if (loader.isLoading) {
            val loadingChunk = Assertions.checkNotNull(this.loadingChunk)!!
            if (isMediaChunk(loadingChunk) &&
                haveReadFromMediaChunk(/* mediaChunkIndex= */ mediaChunks.size - 1)
            ) {
                // Can't cancel anymore because the renderers have read from this chunk.
                return
            }
            if (chunkSource.shouldCancelLoad(positionUs, loadingChunk, readOnlyMediaChunks)) {
                loader.cancelLoading()
                if (isMediaChunk(loadingChunk)) {
                    canceledMediaChunk = loadingChunk as BaseMediaChunk
                }
            }
            return
        }

        val preferredQueueSize = chunkSource.getPreferredQueueSize(positionUs, readOnlyMediaChunks)
        if (preferredQueueSize < mediaChunks.size) {
            discardUpstream(preferredQueueSize)
        }
    }

    private fun discardUpstream(preferredQueueSize: Int) {
        Assertions.checkState(!loader.isLoading)

        val currentQueueSize = mediaChunks.size
        var newQueueSize = C.LENGTH_UNSET
        for (i in preferredQueueSize until currentQueueSize) {
            if (!haveReadFromMediaChunk(i)) {
                // TODO: Sparse tracks (e.g. ESMG) may prevent discarding in almost all cases because it
                // means that most chunks have been read from already. See [internal b/161126666].
                newQueueSize = i
                break
            }
        }
        if (newQueueSize == C.LENGTH_UNSET) {
            return
        }

        val endTimeUs = lastMediaChunk.endTimeUs
        val firstRemovedChunk = discardUpstreamMediaChunksFromIndex(newQueueSize)
        if (mediaChunks.isEmpty()) {
            pendingResetPositionUs = lastSeekPositionUs
        }
        loadingFinished = false
        mediaSourceEventDispatcher.upstreamDiscarded(
            primaryTrackType, firstRemovedChunk.startTimeUs, endTimeUs
        )
    }

    private fun isMediaChunk(chunk: Chunk): Boolean {
        return chunk is BaseMediaChunk
    }

    private fun resetSampleQueues() {
        primarySampleQueue.reset()
        for (embeddedSampleQueue in embeddedSampleQueues) {
            embeddedSampleQueue.reset()
        }
    }

    /** Returns whether samples have been read from media chunk at given index. */
    private fun haveReadFromMediaChunk(mediaChunkIndex: Int): Boolean {
        val mediaChunk = mediaChunks[mediaChunkIndex]
        if (primarySampleQueue.getReadIndex() > mediaChunk.getFirstSampleIndex(0)) {
            return true
        }
        for (i in embeddedSampleQueues.indices) {
            if (embeddedSampleQueues[i].getReadIndex() > mediaChunk.getFirstSampleIndex(i + 1)) {
                return true
            }
        }
        return false
    }

    /* package */ internal val isPendingReset: Boolean
        get() = pendingResetPositionUs != C.TIME_UNSET

    private fun discardDownstreamMediaChunks(discardToSampleIndex: Int) {
        var discardToMediaChunkIndex =
            primarySampleIndexToMediaChunkIndex(discardToSampleIndex, /* minChunkIndex= */ 0)
        // Don't discard any chunks that we haven't reported the primary format change for yet.
        discardToMediaChunkIndex =
            min(discardToMediaChunkIndex, nextNotifyPrimaryFormatMediaChunkIndex)
        if (discardToMediaChunkIndex > 0) {
            Util.removeRange(mediaChunks, /* fromIndex= */ 0, /* toIndex= */ discardToMediaChunkIndex)
            nextNotifyPrimaryFormatMediaChunkIndex -= discardToMediaChunkIndex
        }
    }

    private fun maybeNotifyPrimaryTrackFormatChanged() {
        val readSampleIndex = primarySampleQueue.getReadIndex()
        val notifyToMediaChunkIndex =
            primarySampleIndexToMediaChunkIndex(
                readSampleIndex, /* minChunkIndex= */ nextNotifyPrimaryFormatMediaChunkIndex - 1
            )
        while (nextNotifyPrimaryFormatMediaChunkIndex <= notifyToMediaChunkIndex) {
            maybeNotifyPrimaryTrackFormatChanged(nextNotifyPrimaryFormatMediaChunkIndex++)
        }
    }

    private fun maybeNotifyPrimaryTrackFormatChanged(mediaChunkReadIndex: Int) {
        val currentChunk = mediaChunks[mediaChunkReadIndex]
        val trackFormat = currentChunk.trackFormat
        if (trackFormat != primaryDownstreamTrackFormat) {
            mediaSourceEventDispatcher.downstreamFormatChanged(
                primaryTrackType,
                trackFormat,
                currentChunk.trackSelectionReason,
                currentChunk.trackSelectionData,
                currentChunk.startTimeUs
            )
        }
        primaryDownstreamTrackFormat = trackFormat
    }

    /**
     * Returns the media chunk index corresponding to a given primary sample index.
     *
     * @param primarySampleIndex The primary sample index for which the corresponding media chunk
     *     index is required.
     * @param minChunkIndex A minimum chunk index from which to start searching, or -1 if no hint can
     *     be provided.
     * @return The index of the media chunk corresponding to the sample index, or -1 if the list of
     *     media chunks is empty, or {@code minChunkIndex} if the sample precedes the first chunk in
     *     the search (i.e. the chunk at {@code minChunkIndex}, or at index 0 if {@code minChunkIndex}
     *     is -1.
     */
    private fun primarySampleIndexToMediaChunkIndex(primarySampleIndex: Int, minChunkIndex: Int): Int {
        for (i in minChunkIndex + 1 until mediaChunks.size) {
            if (mediaChunks[i].getFirstSampleIndex(0) > primarySampleIndex) {
                return i - 1
            }
        }
        return mediaChunks.size - 1
    }

    private val lastMediaChunk: BaseMediaChunk
        get() = mediaChunks[mediaChunks.size - 1]

    /**
     * Discard upstream media chunks from {@code chunkIndex} and corresponding samples from sample
     * queues.
     *
     * @param chunkIndex The index of the first chunk to discard.
     * @return The chunk at given index.
     */
    private fun discardUpstreamMediaChunksFromIndex(chunkIndex: Int): BaseMediaChunk {
        val firstRemovedChunk = mediaChunks[chunkIndex]
        Util.removeRange(mediaChunks, /* fromIndex= */ chunkIndex, /* toIndex= */ mediaChunks.size)
        nextNotifyPrimaryFormatMediaChunkIndex =
            max(nextNotifyPrimaryFormatMediaChunkIndex, mediaChunks.size)
        primarySampleQueue.discardUpstreamSamples(firstRemovedChunk.getFirstSampleIndex(0))
        for (i in embeddedSampleQueues.indices) {
            embeddedSampleQueues[i].discardUpstreamSamples(firstRemovedChunk.getFirstSampleIndex(i + 1))
        }
        return firstRemovedChunk
    }

    /** A [SampleStream] embedded in a [ChunkSampleStream]. */
    inner class EmbeddedSampleStream(
        @JvmField val parent: ChunkSampleStream<T>,
        private val sampleQueue: SampleQueue,
        private val index: Int
    ) : SampleStream {

        private var notifiedDownstreamFormat = false

        override fun isReady(): Boolean {
            return !isPendingReset && sampleQueue.isReady(loadingFinished)
        }

        override fun skipData(positionUs: Long): Int {
            if (isPendingReset) {
                return 0
            }
            var skipCount = sampleQueue.getSkipCount(positionUs, loadingFinished)
            val canceledChunk = canceledMediaChunk
            if (canceledChunk != null) {
                // Don't skip into chunk that's going to be discarded.
                // TODO: Support splicing to allow this. See [internal b/161130873].
                val maxSkipCount =
                    canceledChunk.getFirstSampleIndex(/* trackIndex= */ 1 + index) - sampleQueue.getReadIndex()
                skipCount = min(skipCount, maxSkipCount)
            }
            sampleQueue.skip(skipCount)
            if (skipCount > 0) {
                maybeNotifyDownstreamFormat()
            }
            return skipCount
        }

        override fun maybeThrowError() {
            // Do nothing. Errors will be thrown from the primary stream.
        }

        override fun readData(
            formatHolder: FormatHolder?,
            buffer: DecoderInputBuffer?,
            readFlags: Int
        ): Int {
            if (isPendingReset) {
                return C.RESULT_NOTHING_READ
            }
            val canceledChunk = canceledMediaChunk
            if (canceledChunk != null &&
                canceledChunk.getFirstSampleIndex(/* trackIndex= */ 1 + index) <= sampleQueue.getReadIndex()
            ) {
                // Don't read into chunk that's going to be discarded.
                // TODO: Support splicing to allow this. See [internal b/161130873].
                return C.RESULT_NOTHING_READ
            }
            maybeNotifyDownstreamFormat()
            return sampleQueue.read(formatHolder!!, buffer!!, readFlags, loadingFinished)
        }

        fun release() {
            Assertions.checkState(embeddedTracksSelected[index])
            embeddedTracksSelected[index] = false
        }

        private fun maybeNotifyDownstreamFormat() {
            if (!notifiedDownstreamFormat) {
                mediaSourceEventDispatcher.downstreamFormatChanged(
                    embeddedTrackTypes[index],
                    embeddedTrackFormats[index],
                    C.SELECTION_REASON_UNKNOWN,
                    /* trackSelectionData= */ null,
                    lastSeekPositionUs
                )
                notifiedDownstreamFormat = true
            }
        }
    }
}
