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
import com.google.android.exoplayer2.offline.StreamKey
import com.google.android.exoplayer2.source.chunk.Chunk
import com.google.android.exoplayer2.source.chunk.MediaChunk
import com.google.android.exoplayer2.source.chunk.MediaChunkIterator
import com.google.android.exoplayer2.trackselection.ExoTrackSelection
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import java.io.IOException
import java.util.ArrayList
import java.util.Collections
import java.util.HashMap
import java.util.IdentityHashMap
import kotlin.math.max

/** Merges multiple [MediaPeriod]s. */
internal class MergingMediaPeriod(
    private val compositeSequenceableLoaderFactory: CompositeSequenceableLoaderFactory,
    periodTimeOffsetsUs: LongArray,
    vararg periods: MediaPeriod,
) : MediaPeriod, MediaPeriod.Callback {

    private val periods: Array<MediaPeriod> = arrayOf(*periods)
    private val streamPeriodIndices: IdentityHashMap<SampleStream, Int> = IdentityHashMap()
    private val childrenPendingPreparation: ArrayList<MediaPeriod> = ArrayList()
    private val childTrackGroupByMergedTrackGroup: HashMap<TrackGroup, TrackGroup> = HashMap()

    private var callback: MediaPeriod.Callback? = null
    private var trackGroups: TrackGroupArray? = null
    private var enabledPeriods: Array<MediaPeriod> = emptyArray()
    private var compositeSequenceableLoader: SequenceableLoader

    init {
        compositeSequenceableLoader =
            compositeSequenceableLoaderFactory.createCompositeSequenceableLoader()!!
        for (i in this.periods.indices) {
            if (periodTimeOffsetsUs[i] != 0L) {
                this.periods[i] = TimeOffsetMediaPeriod(this.periods[i], periodTimeOffsetsUs[i])
            }
        }
    }

    /**
     * Returns the child period passed to the constructor at the specified index.
     */
    fun getChildPeriod(index: Int): MediaPeriod {
        val period = periods[index]
        return if (period is TimeOffsetMediaPeriod) period.mediaPeriod else period
    }

    override fun prepare(callback: MediaPeriod.Callback?, positionUs: Long) {
        this.callback = callback
        Collections.addAll(childrenPendingPreparation, *periods)
        for (period in periods) {
            period.prepare(this, positionUs)
        }
    }

    @Throws(IOException::class)
    override fun maybeThrowPrepareError() {
        for (period in periods) {
            period.maybeThrowPrepareError()
        }
    }

    override fun getTrackGroups(): TrackGroupArray {
        return checkNotNull(trackGroups)!!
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

        val streamChildIndices = IntArray(validSelections.size)
        val selectionChildIndices = IntArray(validSelections.size)
        for (i in validSelections.indices) {
            val streamChildIndex = if (validStreams[i] == null) null else streamPeriodIndices[validStreams[i]]
            streamChildIndices[i] = streamChildIndex ?: C.INDEX_UNSET
            selectionChildIndices[i] = C.INDEX_UNSET
            if (validSelections[i] != null) {
                val mergedTrackGroup = validSelections[i]!!.trackGroup
                val childTrackGroup = checkNotNull(childTrackGroupByMergedTrackGroup[mergedTrackGroup])!!
                for (j in periods.indices) {
                    if (checkNotNull(periods[j].getTrackGroups()).indexOf(childTrackGroup) != C.INDEX_UNSET) {
                        selectionChildIndices[i] = j
                        break
                    }
                }
            }
        }
        streamPeriodIndices.clear()

        val newStreams = arrayOfNulls<SampleStream>(validSelections.size)
        val childStreams = arrayOfNulls<SampleStream>(validSelections.size)
        val childSelections = arrayOfNulls<ExoTrackSelection>(validSelections.size)
        val enabledPeriodsList = ArrayList<MediaPeriod>(periods.size)
        var targetPositionUs = positionUs

        for (i in periods.indices) {
            for (j in validSelections.indices) {
                childStreams[j] = if (streamChildIndices[j] == i) validStreams[j] else null
                if (selectionChildIndices[j] == i) {
                    val mergedTrackSelection = checkNotNull(validSelections[j])!!
                    val mergedTrackGroup = mergedTrackSelection.trackGroup
                    val childTrackGroup = checkNotNull(childTrackGroupByMergedTrackGroup[mergedTrackGroup])!!
                    childSelections[j] = ForwardingTrackSelection(mergedTrackSelection, childTrackGroup)
                } else {
                    childSelections[j] = null
                }
            }
            val selectPositionUs =
                periods[i].selectTracks(
                    childSelections, validRetain, childStreams, validReset, targetPositionUs,
                )
            if (i == 0) {
                targetPositionUs = selectPositionUs
            } else if (selectPositionUs != targetPositionUs) {
                throw IllegalStateException("Children enabled at different positions.")
            }
            var periodEnabled = false
            for (j in validSelections.indices) {
                if (selectionChildIndices[j] == i) {
                    val childStream = checkNotNull(childStreams[j])!!
                    newStreams[j] = childStream
                    periodEnabled = true
                    streamPeriodIndices[childStream] = i
                } else if (streamChildIndices[j] == i) {
                    com.google.android.exoplayer2.util.Assertions.checkState(childStreams[j] == null)
                }
            }
            if (periodEnabled) {
                enabledPeriodsList.add(periods[i])
            }
        }

        System.arraycopy(newStreams, 0, validStreams, 0, newStreams.size)
        enabledPeriods = enabledPeriodsList.toTypedArray()
        compositeSequenceableLoader =
            compositeSequenceableLoaderFactory.createCompositeSequenceableLoader(*enabledPeriods)!!
        return targetPositionUs
    }

    override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
        for (period in enabledPeriods) {
            period.discardBuffer(positionUs, toKeyframe)
        }
    }

    override fun reevaluateBuffer(positionUs: Long) {
        compositeSequenceableLoader.reevaluateBuffer(positionUs)
    }

    override fun continueLoading(positionUs: Long): Boolean {
        return if (childrenPendingPreparation.isNotEmpty()) {
            val childrenPendingPreparationSize = childrenPendingPreparation.size
            for (i in 0 until childrenPendingPreparationSize) {
                childrenPendingPreparation[i].continueLoading(positionUs)
            }
            false
        } else {
            compositeSequenceableLoader.continueLoading(positionUs)
        }
    }

    override fun isLoading(): Boolean {
        return compositeSequenceableLoader.isLoading()
    }

    override fun getNextLoadPositionUs(): Long {
        return compositeSequenceableLoader.getNextLoadPositionUs()
    }

    override fun readDiscontinuity(): Long {
        var discontinuityUs = C.TIME_UNSET
        for (period in enabledPeriods) {
            val otherDiscontinuityUs = period.readDiscontinuity()
            if (otherDiscontinuityUs != C.TIME_UNSET) {
                if (discontinuityUs == C.TIME_UNSET) {
                    discontinuityUs = otherDiscontinuityUs
                    for (previousPeriod in enabledPeriods) {
                        if (previousPeriod === period) {
                            break
                        }
                        if (previousPeriod.seekToUs(discontinuityUs) != discontinuityUs) {
                            throw IllegalStateException("Unexpected child seekToUs result.")
                        }
                    }
                } else if (otherDiscontinuityUs != discontinuityUs) {
                    throw IllegalStateException("Conflicting discontinuities.")
                }
            } else if (discontinuityUs != C.TIME_UNSET) {
                if (period.seekToUs(discontinuityUs) != discontinuityUs) {
                    throw IllegalStateException("Unexpected child seekToUs result.")
                }
            }
        }
        return discontinuityUs
    }

    override fun getBufferedPositionUs(): Long {
        return compositeSequenceableLoader.getBufferedPositionUs()
    }

    override fun seekToUs(positionUs: Long): Long {
        val targetPositionUs = enabledPeriods[0].seekToUs(positionUs)
        for (i in 1 until enabledPeriods.size) {
            if (enabledPeriods[i].seekToUs(targetPositionUs) != targetPositionUs) {
                throw IllegalStateException("Unexpected child seekToUs result.")
            }
        }
        return targetPositionUs
    }

    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters?): Long {
        val queryPeriod = if (enabledPeriods.isNotEmpty()) enabledPeriods[0] else periods[0]
        return queryPeriod.getAdjustedSeekPositionUs(positionUs, seekParameters)
    }

    override fun onPrepared(mediaPeriod: MediaPeriod?) {
        childrenPendingPreparation.remove(mediaPeriod)
        if (childrenPendingPreparation.isNotEmpty()) {
            return
        }
        var totalTrackGroupCount = 0
        for (period in periods) {
            totalTrackGroupCount += checkNotNull(period.getTrackGroups()).length
        }
        val trackGroupArray = arrayOfNulls<TrackGroup>(totalTrackGroupCount)
        var trackGroupIndex = 0
        for (i in periods.indices) {
            val periodTrackGroups = checkNotNull(periods[i].getTrackGroups())!!
            val periodTrackGroupCount = periodTrackGroups.length
            for (j in 0 until periodTrackGroupCount) {
                val childTrackGroup = periodTrackGroups[j]
                val mergedTrackGroup = childTrackGroup.copyWithId(i.toString() + ":" + childTrackGroup.id)
                childTrackGroupByMergedTrackGroup[mergedTrackGroup] = childTrackGroup
                trackGroupArray[trackGroupIndex++] = mergedTrackGroup
            }
        }
        @Suppress("UNCHECKED_CAST")
        trackGroups = TrackGroupArray(*(trackGroupArray as Array<TrackGroup>))
        checkNotNull(callback)!!.onPrepared(this)
    }

    override fun onContinueLoadingRequested(source: MediaPeriod?) {
        checkNotNull(callback)!!.onContinueLoadingRequested(this)
    }

    private class TimeOffsetMediaPeriod(
        @JvmField val mediaPeriod: MediaPeriod,
        private val timeOffsetUs: Long,
    ) : MediaPeriod, MediaPeriod.Callback {

        private var callback: MediaPeriod.Callback? = null

        override fun prepare(callback: MediaPeriod.Callback?, positionUs: Long) {
            this.callback = callback
            mediaPeriod.prepare(this, positionUs - timeOffsetUs)
        }

        @Throws(IOException::class)
        override fun maybeThrowPrepareError() {
            mediaPeriod.maybeThrowPrepareError()
        }

        override fun getTrackGroups(): TrackGroupArray? {
            return mediaPeriod.getTrackGroups()
        }

        override fun getStreamKeys(trackSelections: List<ExoTrackSelection?>?): List<StreamKey?>? {
            return mediaPeriod.getStreamKeys(trackSelections)
        }

        override fun selectTracks(
            selections: Array<ExoTrackSelection?>?,
            mayRetainStreamFlags: BooleanArray?,
            streams: Array<SampleStream?>?,
            streamResetFlags: BooleanArray?,
            positionUs: Long,
        ): Long {
            val validStreams = checkNotNull(streams)!!
            val childStreams = arrayOfNulls<SampleStream>(validStreams.size)
            for (i in validStreams.indices) {
                val sampleStream = validStreams[i] as TimeOffsetSampleStream?
                childStreams[i] = sampleStream?.getChildStream()
            }
            val startPositionUs =
                mediaPeriod.selectTracks(
                    selections,
                    mayRetainStreamFlags,
                    childStreams,
                    streamResetFlags,
                    positionUs - timeOffsetUs,
                )
            for (i in validStreams.indices) {
                val childStream = childStreams[i]
                if (childStream == null) {
                    validStreams[i] = null
                } else if (validStreams[i] == null || (validStreams[i] as TimeOffsetSampleStream).getChildStream() !== childStream) {
                    validStreams[i] = TimeOffsetSampleStream(childStream, timeOffsetUs)
                }
            }
            return startPositionUs + timeOffsetUs
        }

        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
            mediaPeriod.discardBuffer(positionUs - timeOffsetUs, toKeyframe)
        }

        override fun readDiscontinuity(): Long {
            val discontinuityPositionUs = mediaPeriod.readDiscontinuity()
            return if (discontinuityPositionUs == C.TIME_UNSET) C.TIME_UNSET else discontinuityPositionUs + timeOffsetUs
        }

        override fun seekToUs(positionUs: Long): Long {
            return mediaPeriod.seekToUs(positionUs - timeOffsetUs) + timeOffsetUs
        }

        override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters?): Long {
            return mediaPeriod.getAdjustedSeekPositionUs(positionUs - timeOffsetUs, seekParameters) + timeOffsetUs
        }

        override fun getBufferedPositionUs(): Long {
            val bufferedPositionUs = mediaPeriod.getBufferedPositionUs()
            return if (bufferedPositionUs == C.TIME_END_OF_SOURCE) C.TIME_END_OF_SOURCE else bufferedPositionUs + timeOffsetUs
        }

        override fun getNextLoadPositionUs(): Long {
            val nextLoadPositionUs = mediaPeriod.getNextLoadPositionUs()
            return if (nextLoadPositionUs == C.TIME_END_OF_SOURCE) C.TIME_END_OF_SOURCE else nextLoadPositionUs + timeOffsetUs
        }

        override fun continueLoading(positionUs: Long): Boolean {
            return mediaPeriod.continueLoading(positionUs - timeOffsetUs)
        }

        override fun isLoading(): Boolean {
            return mediaPeriod.isLoading()
        }

        override fun reevaluateBuffer(positionUs: Long) {
            mediaPeriod.reevaluateBuffer(positionUs - timeOffsetUs)
        }

        override fun onPrepared(mediaPeriod: MediaPeriod?) {
            checkNotNull(callback)!!.onPrepared(this)
        }

        override fun onContinueLoadingRequested(source: MediaPeriod?) {
            checkNotNull(callback)!!.onContinueLoadingRequested(this)
        }
    }

    private class TimeOffsetSampleStream(
        private val sampleStream: SampleStream,
        private val timeOffsetUs: Long,
    ) : SampleStream {

        fun getChildStream(): SampleStream {
            return sampleStream
        }

        override fun isReady(): Boolean {
            return sampleStream.isReady()
        }

        @Throws(IOException::class)
        override fun maybeThrowError() {
            sampleStream.maybeThrowError()
        }

        override fun readData(
            formatHolder: FormatHolder?,
            buffer: DecoderInputBuffer?,
            readFlags: Int,
        ): Int {
            val readResult = sampleStream.readData(formatHolder, buffer, readFlags)
            if (readResult == C.RESULT_BUFFER_READ) {
                checkNotNull(buffer)!!.timeUs = max(0L, checkNotNull(buffer).timeUs + timeOffsetUs)
            }
            return readResult
        }

        override fun skipData(positionUs: Long): Int {
            return sampleStream.skipData(positionUs - timeOffsetUs)
        }
    }

    private class ForwardingTrackSelection(
        private val trackSelection: ExoTrackSelection,
        private val trackGroup: TrackGroup,
    ) : ExoTrackSelection {

        override fun getType(): Int {
            return trackSelection.type
        }

        override fun getTrackGroup(): TrackGroup {
            return trackGroup
        }

        override fun length(): Int {
            return trackSelection.length()
        }

        override fun getFormat(index: Int): Format? {
            return trackSelection.getFormat(index)
        }

        override fun getIndexInTrackGroup(index: Int): Int {
            return trackSelection.getIndexInTrackGroup(index)
        }

        override fun indexOf(format: Format?): Int {
            return trackSelection.indexOf(format)
        }

        override fun indexOf(indexInTrackGroup: Int): Int {
            return trackSelection.indexOf(indexInTrackGroup)
        }

        override fun enable() {
            trackSelection.enable()
        }

        override fun disable() {
            trackSelection.disable()
        }

        override fun getSelectedFormat(): Format? {
            return trackSelection.selectedFormat
        }

        override fun getSelectedIndexInTrackGroup(): Int {
            return trackSelection.selectedIndexInTrackGroup
        }

        override fun getSelectedIndex(): Int {
            return trackSelection.selectedIndex
        }

        override fun getSelectionReason(): Int {
            return trackSelection.selectionReason
        }

        override fun getSelectionData(): Any? {
            return trackSelection.selectionData
        }

        override fun onPlaybackSpeed(playbackSpeed: Float) {
            trackSelection.onPlaybackSpeed(playbackSpeed)
        }

        override fun onDiscontinuity() {
            trackSelection.onDiscontinuity()
        }

        override fun onRebuffer() {
            trackSelection.onRebuffer()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean) {
            trackSelection.onPlayWhenReadyChanged(playWhenReady)
        }

        override fun updateSelectedTrack(
            playbackPositionUs: Long,
            bufferedDurationUs: Long,
            availableDurationUs: Long,
            queue: List<MediaChunk?>?,
            mediaChunkIterators: Array<MediaChunkIterator?>?,
        ) {
            @Suppress("UNCHECKED_CAST")
            trackSelection.updateSelectedTrack(
                playbackPositionUs,
                bufferedDurationUs,
                availableDurationUs,
                queue as MutableList<out MediaChunk>?,
                mediaChunkIterators as Array<out MediaChunkIterator>?,
            )
        }

        override fun evaluateQueueSize(playbackPositionUs: Long, queue: List<MediaChunk?>?): Int {
            @Suppress("UNCHECKED_CAST")
            return trackSelection.evaluateQueueSize(playbackPositionUs, queue as MutableList<out MediaChunk>?)
        }

        override fun shouldCancelChunkLoad(
            playbackPositionUs: Long,
            loadingChunk: Chunk?,
            queue: List<MediaChunk?>?,
        ): Boolean {
            @Suppress("UNCHECKED_CAST")
            return trackSelection.shouldCancelChunkLoad(playbackPositionUs, loadingChunk, queue as MutableList<out MediaChunk>?)
        }

        override fun blacklist(index: Int, exclusionDurationMs: Long): Boolean {
            return trackSelection.blacklist(index, exclusionDurationMs)
        }

        override fun isBlacklisted(index: Int, nowMs: Long): Boolean {
            return trackSelection.isBlacklisted(index, nowMs)
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) {
                return true
            }
            if (other !is ForwardingTrackSelection) {
                return false
            }
            return trackSelection == other.trackSelection && trackGroup == other.trackGroup
        }

        override fun hashCode(): Int {
            var result = 17
            result = 31 * result + trackGroup.hashCode()
            result = 31 * result + trackSelection.hashCode()
            return result
        }
    }
}
