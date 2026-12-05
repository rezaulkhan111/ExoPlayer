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
import com.google.android.exoplayer2.FormatHolder
import com.google.android.exoplayer2.SeekParameters
import com.google.android.exoplayer2.decoder.DecoderInputBuffer
import com.google.android.exoplayer2.source.ClippingMediaSource.IllegalClippingException
import com.google.android.exoplayer2.trackselection.ExoTrackSelection
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.Util
import java.io.IOException

/**
 * Wraps a [MediaPeriod] and clips its [SampleStream]s to provide a subsequence of their
 * samples.
 */
class ClippingMediaPeriod(
    /** The [MediaPeriod] wrapped by this clipping media period. */
    @JvmField val mediaPeriod: MediaPeriod,
    enableInitialDiscontinuity: Boolean,
    @JvmField internal var startUs: Long,
    @JvmField internal var endUs: Long,
) : MediaPeriod, MediaPeriod.Callback {

    private var callback: MediaPeriod.Callback? = null
    private var sampleStreams: Array<ClippingSampleStream?> = emptyArray()
    private var pendingInitialDiscontinuityPositionUs: Long = if (enableInitialDiscontinuity) startUs else C.TIME_UNSET
    private var clippingError: IllegalClippingException? = null

    /**
     * Updates the clipping start/end times for this period, in microseconds.
     */
    fun updateClipping(startUs: Long, endUs: Long) {
        this.startUs = startUs
        this.endUs = endUs
    }

    /**
     * Sets a clipping error detected by the media source so that it can be thrown as a period error
     * at the next opportunity.
     */
    fun setClippingError(clippingError: IllegalClippingException) {
        this.clippingError = clippingError
    }

    override fun prepare(callback: MediaPeriod.Callback?, positionUs: Long) {
        this.callback = callback
        mediaPeriod.prepare(this, positionUs)
    }

    @Throws(IOException::class)
    override fun maybeThrowPrepareError() {
        if (clippingError != null) {
            throw clippingError!!
        }
        mediaPeriod.maybeThrowPrepareError()
    }

    override fun getTrackGroups(): TrackGroupArray {
        return mediaPeriod.getTrackGroups()!!
    }

    override fun selectTracks(
        selections: Array<ExoTrackSelection?>?,
        mayRetainStreamFlags: BooleanArray?,
        streams: Array<SampleStream?>?,
        streamResetFlags: BooleanArray?,
        positionUs: Long,
    ): Long {
        val validStreams = checkNotNull(streams)!!
        sampleStreams = arrayOfNulls(validStreams.size)
        val childStreams = arrayOfNulls<SampleStream>(validStreams.size)
        for (i in validStreams.indices) {
            sampleStreams[i] = validStreams[i] as ClippingSampleStream?
            childStreams[i] = sampleStreams[i]?.childStream
        }
        val enablePositionUs =
            mediaPeriod.selectTracks(
                selections, mayRetainStreamFlags, childStreams, streamResetFlags, positionUs,
            )
        pendingInitialDiscontinuityPositionUs =
            if (isPendingInitialDiscontinuity() &&
                positionUs == startUs &&
                shouldKeepInitialDiscontinuity(startUs, selections)
            ) {
                enablePositionUs
            } else {
                C.TIME_UNSET
            }
        checkState(
            enablePositionUs == positionUs ||
                (enablePositionUs >= startUs && (endUs == C.TIME_END_OF_SOURCE || enablePositionUs <= endUs)),
        )
        for (i in validStreams.indices) {
            if (childStreams[i] == null) {
                sampleStreams[i] = null
            } else if (sampleStreams[i] == null || sampleStreams[i]!!.childStream !== childStreams[i]) {
                sampleStreams[i] = ClippingSampleStream(childStreams[i]!!)
            }
            validStreams[i] = sampleStreams[i]
        }
        return enablePositionUs
    }

    override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
        mediaPeriod.discardBuffer(positionUs, toKeyframe)
    }

    override fun reevaluateBuffer(positionUs: Long) {
        mediaPeriod.reevaluateBuffer(positionUs)
    }

    override fun readDiscontinuity(): Long {
        if (isPendingInitialDiscontinuity()) {
            val initialDiscontinuityUs = pendingInitialDiscontinuityPositionUs
            pendingInitialDiscontinuityPositionUs = C.TIME_UNSET
            val childDiscontinuityUs = readDiscontinuity()
            return if (childDiscontinuityUs != C.TIME_UNSET) childDiscontinuityUs else initialDiscontinuityUs
        }
        val discontinuityUs = mediaPeriod.readDiscontinuity()
        if (discontinuityUs == C.TIME_UNSET) {
            return C.TIME_UNSET
        }
        checkState(discontinuityUs >= startUs)
        checkState(endUs == C.TIME_END_OF_SOURCE || discontinuityUs <= endUs)
        return discontinuityUs
    }

    override fun getBufferedPositionUs(): Long {
        val bufferedPositionUs = mediaPeriod.getBufferedPositionUs()
        if (bufferedPositionUs == C.TIME_END_OF_SOURCE ||
            (endUs != C.TIME_END_OF_SOURCE && bufferedPositionUs >= endUs)
        ) {
            return C.TIME_END_OF_SOURCE
        }
        return bufferedPositionUs
    }

    override fun seekToUs(positionUs: Long): Long {
        pendingInitialDiscontinuityPositionUs = C.TIME_UNSET
        for (sampleStream in sampleStreams) {
            sampleStream?.clearSentEos()
        }
        val seekUs = mediaPeriod.seekToUs(positionUs)
        checkState(
            seekUs == positionUs ||
                (seekUs >= startUs && (endUs == C.TIME_END_OF_SOURCE || seekUs <= endUs)),
        )
        return seekUs
    }

    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters?): Long {
        if (positionUs == startUs) {
            return startUs
        }
        val clippedSeekParameters = clipSeekParameters(positionUs, checkNotNull(seekParameters)!!)
        return mediaPeriod.getAdjustedSeekPositionUs(positionUs, clippedSeekParameters)
    }

    override fun getNextLoadPositionUs(): Long {
        val nextLoadPositionUs = mediaPeriod.getNextLoadPositionUs()
        if (nextLoadPositionUs == C.TIME_END_OF_SOURCE ||
            (endUs != C.TIME_END_OF_SOURCE && nextLoadPositionUs >= endUs)
        ) {
            return C.TIME_END_OF_SOURCE
        }
        return nextLoadPositionUs
    }

    override fun continueLoading(positionUs: Long): Boolean {
        return mediaPeriod.continueLoading(positionUs)
    }

    override fun isLoading(): Boolean {
        return mediaPeriod.isLoading()
    }

    override fun onPrepared(mediaPeriod: MediaPeriod?) {
        if (clippingError != null) {
            return
        }
        checkNotNull(callback)!!.onPrepared(this)
    }

    override fun onContinueLoadingRequested(source: MediaPeriod?) {
        checkNotNull(callback)!!.onContinueLoadingRequested(this)
    }

    internal fun isPendingInitialDiscontinuity(): Boolean {
        return pendingInitialDiscontinuityPositionUs != C.TIME_UNSET
    }

    private fun clipSeekParameters(positionUs: Long, seekParameters: SeekParameters): SeekParameters {
        val toleranceBeforeUs =
            Util.constrainValue(
                seekParameters.toleranceBeforeUs, /* min= */ 0, /* max= */ positionUs - startUs,
            )
        val toleranceAfterUs =
            Util.constrainValue(
                seekParameters.toleranceAfterUs,
                /* min= */ 0,
                /* max= */ if (endUs == C.TIME_END_OF_SOURCE) Long.MAX_VALUE else endUs - positionUs,
            )
        return if (toleranceBeforeUs == seekParameters.toleranceBeforeUs &&
            toleranceAfterUs == seekParameters.toleranceAfterUs
        ) {
            seekParameters
        } else {
            SeekParameters(toleranceBeforeUs, toleranceAfterUs)
        }
    }

    private inner class ClippingSampleStream(
        @JvmField val childStream: SampleStream,
    ) : SampleStream {

        private var sentEos: Boolean = false

        fun clearSentEos() {
            sentEos = false
        }

        override fun isReady(): Boolean {
            return !isPendingInitialDiscontinuity() && childStream.isReady()
        }

        @Throws(IOException::class)
        override fun maybeThrowError() {
            childStream.maybeThrowError()
        }

        override fun readData(
            formatHolder: FormatHolder?,
            buffer: DecoderInputBuffer?,
            readFlags: Int,
        ): Int {
            if (isPendingInitialDiscontinuity()) {
                return C.RESULT_NOTHING_READ
            }
            if (sentEos) {
                checkNotNull(buffer)!!.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
                return C.RESULT_BUFFER_READ
            }
            val result = childStream.readData(formatHolder, buffer, readFlags)
            if (result == C.RESULT_FORMAT_READ) {
                val validHolder = checkNotNull(formatHolder)!!
                val format = checkNotNull(validHolder.format)!!
                if (format.encoderDelay != 0 || format.encoderPadding != 0) {
                    val encoderDelay = if (startUs != 0L) 0 else format.encoderDelay
                    val encoderPadding = if (endUs != C.TIME_END_OF_SOURCE) 0 else format.encoderPadding
                    validHolder.format =
                        format
                            .buildUpon()
                            .setEncoderDelay(encoderDelay)
                            .setEncoderPadding(encoderPadding)
                            .build()
                }
                return C.RESULT_FORMAT_READ
            }
            if (endUs != C.TIME_END_OF_SOURCE &&
                ((result == C.RESULT_BUFFER_READ && checkNotNull(buffer)!!.timeUs >= endUs) ||
                    (result == C.RESULT_NOTHING_READ &&
                        getBufferedPositionUs() == C.TIME_END_OF_SOURCE &&
                        !checkNotNull(buffer)!!.waitingForKeys))
            ) {
                val validBuffer = checkNotNull(buffer)!!
                validBuffer.clear()
                validBuffer.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
                sentEos = true
                return C.RESULT_BUFFER_READ
            }
            return result
        }

        override fun skipData(positionUs: Long): Int {
            if (isPendingInitialDiscontinuity()) {
                return C.RESULT_NOTHING_READ
            }
            return childStream.skipData(positionUs)
        }
    }

    companion object {
        private fun shouldKeepInitialDiscontinuity(
            startUs: Long,
            selections: Array<ExoTrackSelection?>?,
        ): Boolean {
            if (startUs != 0L && selections != null) {
                for (trackSelection in selections) {
                    if (trackSelection != null) {
                        val selectedFormat = trackSelection.getSelectedFormat()
                        if (selectedFormat != null && !MimeTypes.allSamplesAreSyncSamples(
                                selectedFormat.sampleMimeType, selectedFormat.codecs,
                            )
                        ) {
                            return true
                        }
                    }
                }
            }
            return false
        }
    }
}
