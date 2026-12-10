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
package com.google.android.exoplayer2.source

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.SeekParameters
import com.google.android.exoplayer2.trackselection.ExoTrackSelection
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Assertions.checkState
import java.io.IOException

/**
 * Media period that defers calling [MediaSource.createPeriod]
 * on a given source until [createPeriod] has been called.
 */
class MaskingMediaPeriod(
    /** The [MediaSource.MediaPeriodId] used to create the masking media period. */
    @JvmField val id: MediaSource.MediaPeriodId,
    private val allocator: Allocator,
    /** Returns the position at which the masking media period was prepared, in microseconds. */
    val preparePositionUs: Long,
) : MediaPeriod, MediaPeriod.Callback {

    /** Listener for preparation events. */
    interface PrepareListener {
        /** Called when preparing the media period completes. */
        fun onPrepareComplete(mediaPeriodId: MediaSource.MediaPeriodId)

        /** Called the first time an error occurs while refreshing source info or preparing the period. */
        fun onPrepareError(mediaPeriodId: MediaSource.MediaPeriodId, exception: IOException)
    }

    private var mediaSource: MediaSource? = null
    private var mediaPeriod: MediaPeriod? = null
    private var callback: MediaPeriod.Callback? = null
    private var listener: PrepareListener? = null
    private var notifiedPrepareError: Boolean = false

    /** Returns the prepare position override set by [overridePreparePositionUs]. */
    var preparePositionOverrideUs: Long = C.TIME_UNSET
        private set

    /** Sets a listener for preparation events. */
    fun setPrepareListener(listener: PrepareListener?) {
        this.listener = listener
    }

    /**
     * Overrides the default prepare position at which to prepare the media period. This method must
     * be called before [createPeriod].
     */
    fun overridePreparePositionUs(preparePositionUs: Long) {
        preparePositionOverrideUs = preparePositionUs
    }

    /** Sets the [MediaSource] that will create the underlying media period. */
    fun setMediaSource(mediaSource: MediaSource) {
        checkState(this.mediaSource == null)
        this.mediaSource = mediaSource
    }

    /**
     * Calls [MediaSource.createPeriod] on the wrapped source
     * then prepares it if [prepare] has been called. Call [releasePeriod] to release the period.
     */
    fun createPeriod(id: MediaSource.MediaPeriodId) {
        val preparePositionUs = getPreparePositionWithOverride(this.preparePositionUs)
        val period = checkNotNull(mediaSource)!!.createPeriod(id, allocator, preparePositionUs)!!
        mediaPeriod = period
        if (callback != null) {
            period.prepare(/* callback= */ this, preparePositionUs)
        }
    }

    /** Releases the period. */
    fun releasePeriod() {
        val period = mediaPeriod
        if (period != null) {
            checkNotNull(mediaSource)!!.releasePeriod(period)
        }
    }

    override fun prepare(callback: MediaPeriod.Callback?, positionUs: Long) {
        this.callback = callback
        val period = mediaPeriod
        if (period != null) {
            period.prepare(/* callback= */ this, getPreparePositionWithOverride(preparePositionUs))
        }
    }

    @Throws(IOException::class)
    override fun maybeThrowPrepareError() {
        try {
            val period = mediaPeriod
            if (period != null) {
                period.maybeThrowPrepareError()
            } else {
                mediaSource?.maybeThrowSourceInfoRefreshError()
            }
        } catch (e: IOException) {
            val listener = this.listener ?: throw e
            if (!notifiedPrepareError) {
                notifiedPrepareError = true
                listener.onPrepareError(id, e)
            }
        }
    }

    override fun getTrackGroups(): TrackGroupArray {
        return checkNotNull(mediaPeriod)!!.getTrackGroups()!!
    }

    override fun selectTracks(
        selections: Array<ExoTrackSelection?>?,
        mayRetainStreamFlags: BooleanArray?,
        streams: Array<SampleStream?>?,
        streamResetFlags: BooleanArray?,
        positionUs: Long,
    ): Long {
        var targetPositionUs = positionUs
        if (preparePositionOverrideUs != C.TIME_UNSET && targetPositionUs == preparePositionUs) {
            targetPositionUs = preparePositionOverrideUs
            preparePositionOverrideUs = C.TIME_UNSET
        }
        return checkNotNull(mediaPeriod)!!
            .selectTracks(selections, mayRetainStreamFlags, streams, streamResetFlags, targetPositionUs)
    }

    override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
        checkNotNull(mediaPeriod)!!.discardBuffer(positionUs, toKeyframe)
    }

    override fun readDiscontinuity(): Long {
        return checkNotNull(mediaPeriod)!!.readDiscontinuity()
    }

    override fun getBufferedPositionUs(): Long {
        return checkNotNull(mediaPeriod)!!.getBufferedPositionUs()
    }

    override fun seekToUs(positionUs: Long): Long {
        return checkNotNull(mediaPeriod)!!.seekToUs(positionUs)
    }

    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters?): Long {
        return checkNotNull(mediaPeriod)!!.getAdjustedSeekPositionUs(positionUs, seekParameters)
    }

    override fun getNextLoadPositionUs(): Long {
        return checkNotNull(mediaPeriod)!!.getNextLoadPositionUs()
    }

    override fun reevaluateBuffer(positionUs: Long) {
        checkNotNull(mediaPeriod)!!.reevaluateBuffer(positionUs)
    }

    override fun continueLoading(positionUs: Long): Boolean {
        return mediaPeriod?.continueLoading(positionUs) == true
    }

    override fun isLoading(): Boolean {
        return mediaPeriod?.isLoading() == true
    }

    override fun onContinueLoadingRequested(source: MediaPeriod?) {
        checkNotNull(callback)!!.onContinueLoadingRequested(this)
    }

    override fun onPrepared(mediaPeriod: MediaPeriod?) {
        checkNotNull(callback)!!.onPrepared(this)
        listener?.onPrepareComplete(id)
    }

    private fun getPreparePositionWithOverride(preparePositionUs: Long): Long {
        return if (preparePositionOverrideUs != C.TIME_UNSET) preparePositionOverrideUs else preparePositionUs
    }
}
