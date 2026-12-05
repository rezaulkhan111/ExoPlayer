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

import android.net.Uri
import androidx.annotation.IntRange
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.FormatHolder
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.SeekParameters
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.decoder.DecoderInputBuffer
import com.google.android.exoplayer2.trackselection.ExoTrackSelection
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.Util
import com.google.errorprone.annotations.CanIgnoreReturnValue
import kotlin.math.min

/** Media source with a single period consisting of silent raw audio of a given duration. */
class SilenceMediaSource private constructor(
    private val durationUs: Long,
    private val mediaItem: MediaItem,
) : BaseMediaSource() {

    init {
        Assertions.checkArgument(durationUs >= 0)
    }

    /**
     * Creates a new media source providing silent audio of the given duration.
     *
     * @param durationUs The duration of silent audio to output, in microseconds.
     */
    constructor(durationUs: Long) : this(durationUs, MEDIA_ITEM)

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        refreshSourceInfo(
            SinglePeriodTimeline(
                durationUs,
                /* isSeekable= */ true,
                /* isDynamic= */ false,
                /* useLiveConfiguration= */ false,
                /* manifest= */ null,
                mediaItem,
            ),
        )
    }

    override fun maybeThrowSourceInfoRefreshError() {}

    override fun createPeriod(id: MediaSource.MediaPeriodId?, allocator: Allocator?, startPositionUs: Long): MediaPeriod {
        return SilenceMediaPeriod(durationUs)
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod?) {}

    override fun getMediaItem(): MediaItem {
        return mediaItem
    }

    override fun releaseSourceInternal() {}

    /** Factory for [SilenceMediaSource]s. */
    class Factory {

        private var durationUs: Long = 0
        private var tag: Any? = null

        /**
         * Sets the duration of the silent audio. The value needs to be a positive value.
         *
         * @param durationUs The duration of silent audio to output, in microseconds.
         * @return This factory, for convenience.
         */
        @CanIgnoreReturnValue
        fun setDurationUs(@IntRange(from = 1) durationUs: Long): Factory {
            this.durationUs = durationUs
            return this
        }

        /**
         * Sets a tag for the media source which will be published in the [Timeline] of the source
         * as [MediaItem.LocalConfiguration.tag].
         *
         * @param tag A tag for the media source.
         * @return This factory, for convenience.
         */
        @CanIgnoreReturnValue
        fun setTag(tag: Any?): Factory {
            this.tag = tag
            return this
        }

        /**
         * Creates a new [SilenceMediaSource].
         *
         * @throws IllegalStateException if the duration is a non-positive value.
         */
        fun createMediaSource(): SilenceMediaSource {
            Assertions.checkState(durationUs > 0)
            return SilenceMediaSource(durationUs, MEDIA_ITEM.buildUpon().setTag(tag).build())
        }
    }

    private class SilenceMediaPeriod(private val durationUs: Long) : MediaPeriod {

        private val sampleStreams = ArrayList<SampleStream>()

        override fun prepare(callback: MediaPeriod.Callback?, positionUs: Long) {
            checkNotNull(callback)!!.onPrepared(this)
        }

        override fun maybeThrowPrepareError() {}

        override fun getTrackGroups(): TrackGroupArray {
            return TRACKS
        }

        override fun selectTracks(
            selections: Array<ExoTrackSelection?>?,
            mayRetainStreamFlags: BooleanArray?,
            streams: Array<SampleStream?>?,
            streamResetFlags: BooleanArray?,
            positionUs: Long,
        ): Long {
            val validSelections = checkNotNull(selections)!!
            val validRetain = checkNotNull(mayRetainStreamFlags)!!
            val validStreams = checkNotNull(streams)!!
            val validReset = checkNotNull(streamResetFlags)!!
            val constrainedPositionUs = constrainSeekPosition(positionUs)
            for (i in validSelections.indices) {
                if (validStreams[i] != null && ((validSelections[i] == null) || (!validRetain[i]))) {
                    sampleStreams.remove(validStreams[i])
                    validStreams[i] = null
                }
                if (validStreams[i] == null && validSelections[i] != null) {
                    val stream = SilenceSampleStream(durationUs)
                    stream.seekTo(constrainedPositionUs)
                    sampleStreams.add(stream)
                    validStreams[i] = stream
                    validReset[i] = true
                }
            }
            return constrainedPositionUs
        }

        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {}

        override fun readDiscontinuity(): Long {
            return C.TIME_UNSET
        }

        override fun seekToUs(positionUs: Long): Long {
            val constrainedPositionUs = constrainSeekPosition(positionUs)
            for (i in sampleStreams.indices) {
                (sampleStreams[i] as SilenceSampleStream).seekTo(constrainedPositionUs)
            }
            return constrainedPositionUs
        }

        override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters?): Long {
            return constrainSeekPosition(positionUs)
        }

        override fun getBufferedPositionUs(): Long {
            return C.TIME_END_OF_SOURCE
        }

        override fun getNextLoadPositionUs(): Long {
            return C.TIME_END_OF_SOURCE
        }

        override fun continueLoading(positionUs: Long): Boolean {
            return false
        }

        override fun isLoading(): Boolean {
            return false
        }

        override fun reevaluateBuffer(positionUs: Long) {}

        private fun constrainSeekPosition(positionUs: Long): Long {
            return Util.constrainValue(positionUs, 0, durationUs)
        }

        companion object {
            private val TRACKS = TrackGroupArray(TrackGroup(FORMAT))
        }
    }

    private class SilenceSampleStream(durationUs: Long) : SampleStream {

        private val durationBytes: Long = getAudioByteCount(durationUs)
        private var sentFormat: Boolean = false
        private var positionBytes: Long = 0

        init {
            seekTo(0)
        }

        fun seekTo(positionUs: Long) {
            positionBytes = Util.constrainValue(getAudioByteCount(positionUs), 0, durationBytes)
        }

        override fun isReady(): Boolean {
            return true
        }

        override fun maybeThrowError() {}

        override fun readData(
            formatHolder: FormatHolder?,
            buffer: DecoderInputBuffer?,
            readFlags: Int,
        ): Int {
            if (!sentFormat || (readFlags and SampleStream.FLAG_REQUIRE_FORMAT) != 0) {
                checkNotNull(formatHolder)!!.format = FORMAT
                sentFormat = true
                return C.RESULT_FORMAT_READ
            }

            val bytesRemaining = durationBytes - positionBytes
            if (bytesRemaining == 0L) {
                checkNotNull(buffer)!!.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
                return C.RESULT_BUFFER_READ
            }

            val validBuffer = checkNotNull(buffer)!!
            validBuffer.timeUs = getAudioPositionUs(positionBytes)
            validBuffer.addFlag(C.BUFFER_FLAG_KEY_FRAME)
            val bytesToWrite = min(SILENCE_SAMPLE.size.toLong(), bytesRemaining).toInt()
            if ((readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA) == 0) {
                validBuffer.ensureSpaceForWrite(bytesToWrite)
                validBuffer.data!!.put(SILENCE_SAMPLE, /* offset= */ 0, bytesToWrite)
            }
            if ((readFlags and SampleStream.FLAG_PEEK) == 0) {
                positionBytes += bytesToWrite
            }
            return C.RESULT_BUFFER_READ
        }

        override fun skipData(positionUs: Long): Int {
            val oldPositionBytes = positionBytes
            seekTo(positionUs)
            return ((positionBytes - oldPositionBytes) / SILENCE_SAMPLE.size).toInt()
        }
    }

    companion object {
        /** The media id used by any media item of silence media sources. */
        const val MEDIA_ID = "SilenceMediaSource"

        private const val SAMPLE_RATE_HZ = 44100
        private const val PCM_ENCODING = C.ENCODING_PCM_16BIT
        private const val CHANNEL_COUNT = 2
        private val FORMAT =
            Format.Builder()
                .setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setChannelCount(CHANNEL_COUNT)
                .setSampleRate(SAMPLE_RATE_HZ)
                .setPcmEncoding(PCM_ENCODING)
                .build()
        private val MEDIA_ITEM =
            MediaItem.Builder()
                .setMediaId(MEDIA_ID)
                .setUri(Uri.EMPTY)
                .setMimeType(FORMAT.sampleMimeType)
                .build()
        private val SILENCE_SAMPLE =
            ByteArray(Util.getPcmFrameSize(PCM_ENCODING, CHANNEL_COUNT) * 1024)

        private fun getAudioByteCount(durationUs: Long): Long {
            val audioSampleCount = durationUs * SAMPLE_RATE_HZ / C.MICROS_PER_SECOND
            return Util.getPcmFrameSize(PCM_ENCODING, CHANNEL_COUNT) * audioSampleCount
        }

        private fun getAudioPositionUs(bytes: Long): Long {
            val audioSampleCount = bytes / Util.getPcmFrameSize(PCM_ENCODING, CHANNEL_COUNT)
            return audioSampleCount * C.MICROS_PER_SECOND / SAMPLE_RATE_HZ
        }
    }
}
