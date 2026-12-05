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

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.FormatHolder
import com.google.android.exoplayer2.SeekParameters
import com.google.android.exoplayer2.decoder.DecoderInputBuffer
import com.google.android.exoplayer2.source.MediaSourceEventListener.EventDispatcher
import com.google.android.exoplayer2.trackselection.ExoTrackSelection
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSourceUtil
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import com.google.android.exoplayer2.upstream.Loader
import com.google.android.exoplayer2.upstream.StatsDataSource
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.Util
import java.io.IOException
import java.util.Arrays

/** A [MediaPeriod] with a single sample. */
internal class SingleSampleMediaPeriod(
    private val dataSpec: DataSpec,
    private val dataSourceFactory: DataSource.Factory,
    private val transferListener: TransferListener?,
    @JvmField internal val format: Format,
    private val durationUs: Long,
    private val loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
    private val eventDispatcher: EventDispatcher,
    @JvmField internal val treatLoadErrorsAsEndOfStream: Boolean,
) : MediaPeriod, Loader.Callback<SingleSampleMediaPeriod.SourceLoadable> {

    private val tracks: TrackGroupArray = TrackGroupArray(TrackGroup(format))
    private val sampleStreams: ArrayList<SampleStreamImpl> = ArrayList()

    @JvmField internal val loader: Loader = Loader("SingleSampleMediaPeriod")

    @JvmField internal var loadingFinished: Boolean = false
    @JvmField internal var sampleData: ByteArray? = null
    @JvmField internal var sampleSize: Int = 0

    fun release() {
        loader.release()
    }

    override fun prepare(callback: MediaPeriod.Callback?, positionUs: Long) {
        checkNotNull(callback)!!.onPrepared(this)
    }

    override fun maybeThrowPrepareError() {
        // Do nothing.
    }

    override fun getTrackGroups(): TrackGroupArray {
        return tracks
    }

    override fun selectTracks(
        selections: Array<ExoTrackSelection?>?,
        mayRetainStreamFlags: BooleanArray?,
        streams: Array<SampleStream?>?,
        streamResetFlags: BooleanArray?,
        positionUs: Long,
    ): Long {
        val validSelections = checkNotNull(selections)!!
        val validStreams = checkNotNull(streams)!!
        val validRetain = checkNotNull(mayRetainStreamFlags)!!
        val validReset = checkNotNull(streamResetFlags)!!
        for (i in validSelections.indices) {
            if (validStreams[i] != null && (validSelections[i] == null || !validRetain[i])) {
                sampleStreams.remove(validStreams[i])
                validStreams[i] = null
            }
            if (validStreams[i] == null && validSelections[i] != null) {
                val stream = SampleStreamImpl()
                sampleStreams.add(stream)
                validStreams[i] = stream
                validReset[i] = true
            }
        }
        return positionUs
    }

    override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
        // Do nothing.
    }

    override fun reevaluateBuffer(positionUs: Long) {
        // Do nothing.
    }

    override fun continueLoading(positionUs: Long): Boolean {
        if (loadingFinished || loader.isLoading || loader.hasFatalError()) {
            return false
        }
        val dataSource = dataSourceFactory.createDataSource()!!
        if (transferListener != null) {
            dataSource.addTransferListener(transferListener)
        }
        val loadable = SourceLoadable(dataSpec, dataSource)
        val elapsedRealtimeMs =
            loader.startLoading(
                loadable,
                /* callback= */ this,
                loadErrorHandlingPolicy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA),
            )
        eventDispatcher.loadStarted(
            LoadEventInfo(loadable.loadTaskId, dataSpec, elapsedRealtimeMs),
            C.DATA_TYPE_MEDIA,
            C.TRACK_TYPE_UNKNOWN,
            format,
            C.SELECTION_REASON_UNKNOWN,
            /* trackSelectionData= */ null,
            /* mediaStartTimeUs= */ 0,
            durationUs,
        )
        return true
    }

    override fun isLoading(): Boolean {
        return loader.isLoading
    }

    override fun readDiscontinuity(): Long {
        return C.TIME_UNSET
    }

    override fun getNextLoadPositionUs(): Long {
        return if (loadingFinished || loader.isLoading) C.TIME_END_OF_SOURCE else 0
    }

    override fun getBufferedPositionUs(): Long {
        return if (loadingFinished) C.TIME_END_OF_SOURCE else 0
    }

    override fun seekToUs(positionUs: Long): Long {
        for (i in sampleStreams.indices) {
            sampleStreams[i].reset()
        }
        return positionUs
    }

    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters?): Long {
        return positionUs
    }

    // Loader.Callback implementation.

    override fun onLoadCompleted(
        loadable: SourceLoadable,
        elapsedRealtimeMs: Long,
        loadDurationMs: Long,
    ) {
        sampleSize = loadable.dataSource.bytesRead.toInt()
        sampleData = checkNotNull(loadable.sampleData)!!
        loadingFinished = true
        val dataSource = loadable.dataSource
        val loadEventInfo =
            LoadEventInfo(
                loadable.loadTaskId,
                loadable.dataSpec,
                dataSource.lastOpenedUri,
                dataSource.lastResponseHeaders,
                elapsedRealtimeMs,
                loadDurationMs,
                sampleSize.toLong(),
            )
        loadErrorHandlingPolicy.onLoadTaskConcluded(loadable.loadTaskId)
        eventDispatcher.loadCompleted(
            loadEventInfo,
            C.DATA_TYPE_MEDIA,
            C.TRACK_TYPE_UNKNOWN,
            format,
            C.SELECTION_REASON_UNKNOWN,
            /* trackSelectionData= */ null,
            /* mediaStartTimeUs= */ 0,
            durationUs,
        )
    }

    override fun onLoadCanceled(
        loadable: SourceLoadable,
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
        eventDispatcher.loadCanceled(
            loadEventInfo,
            C.DATA_TYPE_MEDIA,
            C.TRACK_TYPE_UNKNOWN,
            /* trackFormat= */ null,
            C.SELECTION_REASON_UNKNOWN,
            /* trackSelectionData= */ null,
            /* mediaStartTimeUs= */ 0,
            durationUs,
        )
    }

    override fun onLoadError(
        loadable: SourceLoadable,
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
                format,
                C.SELECTION_REASON_UNKNOWN,
                /* trackSelectionData= */ null,
                /* mediaStartTimeMs= */ 0,
                Util.usToMs(durationUs),
            )
        val retryDelay =
            loadErrorHandlingPolicy.getRetryDelayMsFor(
                LoadErrorInfo(loadEventInfo, mediaLoadData, error, errorCount),
            )
        val errorCanBePropagated =
            retryDelay == C.TIME_UNSET ||
                errorCount >= loadErrorHandlingPolicy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA)

        val action: Loader.LoadErrorAction
        if (treatLoadErrorsAsEndOfStream && errorCanBePropagated) {
            Log.w(TAG, "Loading failed, treating as end-of-stream.", error)
            loadingFinished = true
            action = Loader.DONT_RETRY
        } else {
            action =
                if (retryDelay != C.TIME_UNSET) {
                    Loader.createRetryAction(/* resetErrorCount= */ false, retryDelay)
                } else {
                    Loader.DONT_RETRY_FATAL
                }
        }
        val wasCanceled = !action.isRetry
        eventDispatcher.loadError(
            loadEventInfo,
            C.DATA_TYPE_MEDIA,
            C.TRACK_TYPE_UNKNOWN,
            format,
            C.SELECTION_REASON_UNKNOWN,
            /* trackSelectionData= */ null,
            /* mediaStartTimeUs= */ 0,
            durationUs,
            error,
            wasCanceled,
        )
        if (wasCanceled) {
            loadErrorHandlingPolicy.onLoadTaskConcluded(loadable.loadTaskId)
        }
        return action
    }

    private inner class SampleStreamImpl : SampleStream {

        private var streamState: Int = 0
        private var notifiedDownstreamFormat: Boolean = false

        fun reset() {
            if (streamState == STREAM_STATE_END_OF_STREAM) {
                streamState = STREAM_STATE_SEND_SAMPLE
            }
        }

        override fun isReady(): Boolean {
            return loadingFinished
        }

        @Throws(IOException::class)
        override fun maybeThrowError() {
            if (!treatLoadErrorsAsEndOfStream) {
                loader.maybeThrowError()
            }
        }

        override fun readData(
            formatHolder: FormatHolder?,
            buffer: DecoderInputBuffer?,
            readFlags: Int,
        ): Int {
            maybeNotifyDownstreamFormat()
            if (loadingFinished && sampleData == null) {
                streamState = STREAM_STATE_END_OF_STREAM
            }

            if (streamState == STREAM_STATE_END_OF_STREAM) {
                checkNotNull(buffer)!!.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
                return C.RESULT_BUFFER_READ
            }

            if ((readFlags and SampleStream.FLAG_REQUIRE_FORMAT) != 0 || streamState == STREAM_STATE_SEND_FORMAT) {
                checkNotNull(formatHolder)!!.format = format
                streamState = STREAM_STATE_SEND_SAMPLE
                return C.RESULT_FORMAT_READ
            }

            if (!loadingFinished) {
                return C.RESULT_NOTHING_READ
            }
            checkNotNull(sampleData)

            val validBuffer = checkNotNull(buffer)!!
            validBuffer.addFlag(C.BUFFER_FLAG_KEY_FRAME)
            validBuffer.timeUs = 0
            if ((readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA) == 0) {
                validBuffer.ensureSpaceForWrite(sampleSize)
                validBuffer.data!!.put(sampleData!!, 0, sampleSize)
            }
            if ((readFlags and SampleStream.FLAG_PEEK) == 0) {
                streamState = STREAM_STATE_END_OF_STREAM
            }
            return C.RESULT_BUFFER_READ
        }

        override fun skipData(positionUs: Long): Int {
            maybeNotifyDownstreamFormat()
            if (positionUs > 0 && streamState != STREAM_STATE_END_OF_STREAM) {
                streamState = STREAM_STATE_END_OF_STREAM
                return 1
            }
            return 0
        }

        private fun maybeNotifyDownstreamFormat() {
            if (!notifiedDownstreamFormat) {
                eventDispatcher.downstreamFormatChanged(
                    MimeTypes.getTrackType(format.sampleMimeType),
                    format,
                    C.SELECTION_REASON_UNKNOWN,
                    /* trackSelectionData= */ null,
                    /* mediaTimeUs= */ 0,
                )
                notifiedDownstreamFormat = true
            }
        }
    }

    internal class SourceLoadable(
        @JvmField val dataSpec: DataSpec,
        dataSource: DataSource,
    ) : Loader.Loadable {

        @JvmField val loadTaskId: Long = LoadEventInfo.getNewId()
        @JvmField val dataSource: StatsDataSource = StatsDataSource(dataSource)
        @JvmField var sampleData: ByteArray? = null

        override fun cancelLoad() {
            // Never happens.
        }

        @Throws(IOException::class)
        override fun load() {
            dataSource.resetBytesRead()
            try {
                dataSource.open(dataSpec)
                var result = 0
                while (result != C.RESULT_END_OF_INPUT) {
                    val sampleSize = dataSource.bytesRead.toInt()
                    if (sampleData == null) {
                        sampleData = ByteArray(INITIAL_SAMPLE_SIZE)
                    } else if (sampleSize == sampleData!!.size) {
                        sampleData = Arrays.copyOf(sampleData!!, sampleData!!.size * 2)
                    }
                    result = dataSource.read(sampleData!!, sampleSize, sampleData!!.size - sampleSize)
                }
            } finally {
                DataSourceUtil.closeQuietly(dataSource)
            }
        }
    }

    companion object {
        private const val TAG = "SingleSampleMediaPeriod"
        private const val INITIAL_SAMPLE_SIZE = 1024

        private const val STREAM_STATE_SEND_FORMAT = 0
        private const val STREAM_STATE_SEND_SAMPLE = 1
        private const val STREAM_STATE_END_OF_STREAM = 2
    }
}
