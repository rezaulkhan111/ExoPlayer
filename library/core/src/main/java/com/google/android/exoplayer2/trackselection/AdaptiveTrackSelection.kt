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
package com.google.android.exoplayer2.trackselection

import androidx.annotation.CallSuper
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.source.MediaSource.MediaPeriodId
import com.google.android.exoplayer2.source.TrackGroup
import com.google.android.exoplayer2.source.chunk.MediaChunk
import com.google.android.exoplayer2.source.chunk.MediaChunkIterator
import com.google.android.exoplayer2.upstream.BandwidthMeter
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Clock
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.Util
import com.google.common.collect.ImmutableList
import com.google.common.collect.Iterables
import com.google.common.collect.MultimapBuilder
import java.util.Arrays
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * A bandwidth based adaptive [ExoTrackSelection], whose selected track is updated to be the
 * one of highest quality given the current network conditions and the state of the buffer.
 */
open class AdaptiveTrackSelection @JvmOverloads constructor(
    group: TrackGroup,
    tracks: IntArray,
    type: Int = TrackSelection.TYPE_UNSET,
    bandwidthMeter: BandwidthMeter,
    minDurationForQualityIncreaseMs: Long = DEFAULT_MIN_DURATION_FOR_QUALITY_INCREASE_MS.toLong(),
    maxDurationForQualityDecreaseMs: Long = DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS.toLong(),
    minDurationToRetainAfterDiscardMs: Long = DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS.toLong(),
    private val maxWidthToDiscard: Int = DEFAULT_MAX_WIDTH_TO_DISCARD,
    private val maxHeightToDiscard: Int = DEFAULT_MAX_HEIGHT_TO_DISCARD,
    private val bandwidthFraction: Float = DEFAULT_BANDWIDTH_FRACTION,
    private val bufferedFractionToLiveEdgeForQualityIncrease: Float = DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE,
    adaptationCheckpoints: List<AdaptationCheckpoint> = emptyList(),
    private val clock: Clock = Clock.DEFAULT,
) : BaseTrackSelection(group, tracks, type) {

    /** Factory for [AdaptiveTrackSelection] instances. */
    open class Factory @JvmOverloads constructor(
        private val minDurationForQualityIncreaseMs: Int = DEFAULT_MIN_DURATION_FOR_QUALITY_INCREASE_MS,
        private val maxDurationForQualityDecreaseMs: Int = DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS,
        private val minDurationToRetainAfterDiscardMs: Int = DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS,
        private val maxWidthToDiscard: Int = DEFAULT_MAX_WIDTH_TO_DISCARD,
        private val maxHeightToDiscard: Int = DEFAULT_MAX_HEIGHT_TO_DISCARD,
        private val bandwidthFraction: Float = DEFAULT_BANDWIDTH_FRACTION,
        private val bufferedFractionToLiveEdgeForQualityIncrease: Float = DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE,
        private val clock: Clock = Clock.DEFAULT,
    ) : ExoTrackSelection.Factory {

        /** Creates an adaptive track selection factory. */
        constructor(
            minDurationForQualityIncreaseMs: Int,
            maxDurationForQualityDecreaseMs: Int,
            minDurationToRetainAfterDiscardMs: Int,
            bandwidthFraction: Float,
        ) : this(
            minDurationForQualityIncreaseMs,
            maxDurationForQualityDecreaseMs,
            minDurationToRetainAfterDiscardMs,
            DEFAULT_MAX_WIDTH_TO_DISCARD,
            DEFAULT_MAX_HEIGHT_TO_DISCARD,
            bandwidthFraction,
            DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE,
            Clock.DEFAULT,
        )

        /** Creates an adaptive track selection factory. */
        constructor(
            minDurationForQualityIncreaseMs: Int,
            maxDurationForQualityDecreaseMs: Int,
            minDurationToRetainAfterDiscardMs: Int,
            maxWidthToDiscard: Int,
            maxHeightToDiscard: Int,
            bandwidthFraction: Float,
        ) : this(
            minDurationForQualityIncreaseMs,
            maxDurationForQualityDecreaseMs,
            minDurationToRetainAfterDiscardMs,
            maxWidthToDiscard,
            maxHeightToDiscard,
            bandwidthFraction,
            DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE,
            Clock.DEFAULT,
        )

        /** Creates an adaptive track selection factory. */
        constructor(
            minDurationForQualityIncreaseMs: Int,
            maxDurationForQualityDecreaseMs: Int,
            minDurationToRetainAfterDiscardMs: Int,
            bandwidthFraction: Float,
            bufferedFractionToLiveEdgeForQualityIncrease: Float,
            clock: Clock,
        ) : this(
            minDurationForQualityIncreaseMs,
            maxDurationForQualityDecreaseMs,
            minDurationToRetainAfterDiscardMs,
            DEFAULT_MAX_WIDTH_TO_DISCARD,
            DEFAULT_MAX_HEIGHT_TO_DISCARD,
            bandwidthFraction,
            bufferedFractionToLiveEdgeForQualityIncrease,
            clock,
        )

        override fun createTrackSelections(
            definitions: Array<ExoTrackSelection.Definition?>?,
            bandwidthMeter: BandwidthMeter?,
            mediaPeriodId: MediaPeriodId?,
            timeline: Timeline?,
        ): Array<ExoTrackSelection?>? {
            if ((definitions == null) || (bandwidthMeter == null)) {
                return arrayOfNulls(0)
            }
            val adaptationCheckpoints = getAdaptationCheckpoints(definitions)
            val selections = arrayOfNulls<ExoTrackSelection>(definitions.size)
            for (i in definitions.indices) {
                val definition = definitions[i] ?: continue
                val tracks = definition.tracks ?: continue
                if (tracks.isEmpty()) {
                    continue
                }
                selections[i] =
                    if (tracks.size == 1) {
                        FixedTrackSelection(definition.group!!, tracks[0], definition.type)
                    } else {
                        createAdaptiveTrackSelection(
                            definition.group!!,
                            tracks,
                            definition.type,
                            bandwidthMeter,
                            adaptationCheckpoints[i],
                        )
                    }
            }
            return selections
        }

        /**
         * Creates a single adaptive selection for the given group, bandwidth meter and tracks.
         */
        protected open fun createAdaptiveTrackSelection(
            group: TrackGroup,
            tracks: IntArray,
            type: Int,
            bandwidthMeter: BandwidthMeter,
            adaptationCheckpoints: ImmutableList<AdaptationCheckpoint>,
        ): AdaptiveTrackSelection {
            return AdaptiveTrackSelection(
                group,
                tracks,
                type,
                bandwidthMeter,
                minDurationForQualityIncreaseMs.toLong(),
                maxDurationForQualityDecreaseMs.toLong(),
                minDurationToRetainAfterDiscardMs.toLong(),
                maxWidthToDiscard,
                maxHeightToDiscard,
                bandwidthFraction,
                bufferedFractionToLiveEdgeForQualityIncrease,
                adaptationCheckpoints,
                clock,
            )
        }
    }

    companion object {
        private const val TAG = "AdaptiveTrackSelection"

        const val DEFAULT_MIN_DURATION_FOR_QUALITY_INCREASE_MS = 10_000
        const val DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS = 25_000
        const val DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS = 25_000
        const val DEFAULT_MAX_WIDTH_TO_DISCARD = 1279
        const val DEFAULT_MAX_HEIGHT_TO_DISCARD = 719
        const val DEFAULT_BANDWIDTH_FRACTION = 0.7f
        const val DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE = 0.75f

        private const val MIN_TIME_BETWEEN_BUFFER_REEVALUTATION_MS = 1000L

        /**
         * Returns adaptation checkpoints for allocating bandwidth for adaptive track selections.
         */
        private fun getAdaptationCheckpoints(
            definitions: Array<ExoTrackSelection.Definition?>,
        ): ImmutableList<ImmutableList<AdaptationCheckpoint>> {
            val checkPointBuilders = ArrayList<ImmutableList.Builder<AdaptationCheckpoint>?>()
            for (definition in definitions) {
                val tracks = definition?.tracks
                if ((definition != null) && (tracks != null) && tracks.size > 1) {
                    val builder = ImmutableList.builder<AdaptationCheckpoint>()
                    // Add initial all-zero checkpoint.
                    builder.add(AdaptationCheckpoint(/* totalBandwidth= */ 0, /* allocatedBandwidth= */ 0))
                    checkPointBuilders.add(builder)
                } else {
                    checkPointBuilders.add(null)
                }
            }
            // Add minimum bitrate selection checkpoint.
            val trackBitrates = getSortedTrackBitrates(definitions)
            val currentTrackIndices = IntArray(trackBitrates.size)
            val currentTrackBitrates = LongArray(trackBitrates.size)
            for (i in trackBitrates.indices) {
                currentTrackBitrates[i] = if (trackBitrates[i].isEmpty()) 0 else trackBitrates[i][0]
            }
            addCheckpoint(checkPointBuilders, currentTrackBitrates)
            // Iterate through all adaptive checkpoints.
            val switchOrder = getSwitchOrder(trackBitrates)
            for (i in switchOrder.indices) {
                val switchIndex = switchOrder[i]
                val newTrackIndex = ++currentTrackIndices[switchIndex]
                currentTrackBitrates[switchIndex] = trackBitrates[switchIndex][newTrackIndex]
                addCheckpoint(checkPointBuilders, currentTrackBitrates)
            }
            // Add final checkpoint to extrapolate additional bandwidth for adaptive selections.
            for (i in definitions.indices) {
                if (checkPointBuilders[i] != null) {
                    currentTrackBitrates[i] *= 2
                }
            }
            addCheckpoint(checkPointBuilders, currentTrackBitrates)
            val output = ImmutableList.builder<ImmutableList<AdaptationCheckpoint>>()
            for (builder in checkPointBuilders) {
                output.add(builder?.build() ?: ImmutableList.of())
            }
            return output.build()
        }

        /** Returns sorted track bitrates for all selected tracks. */
        private fun getSortedTrackBitrates(definitions: Array<ExoTrackSelection.Definition?>): Array<LongArray> {
            val trackBitrates = Array(definitions.size) { LongArray(0) }
            for (i in definitions.indices) {
                val definition = definitions[i]
                val tracks = definition?.tracks
                if (definition == null || tracks == null || definition.group == null) {
                    trackBitrates[i] = LongArray(0)
                    continue
                }
                trackBitrates[i] = LongArray(tracks.size)
                for (j in tracks.indices) {
                    val bitrate = definition.group!!.getFormat(tracks[j]).bitrate.toLong()
                    trackBitrates[i][j] = if (bitrate == Format.NO_VALUE.toLong()) 0 else bitrate
                }
                Arrays.sort(trackBitrates[i])
            }
            return trackBitrates
        }

        /**
         * Returns order of track indices in which the respective track should be switched up.
         */
        private fun getSwitchOrder(trackBitrates: Array<LongArray>): ImmutableList<Int> {
            val switchPoints = MultimapBuilder.treeKeys().arrayListValues().build<Double, Int>()
            for (i in trackBitrates.indices) {
                if (trackBitrates[i].size <= 1) {
                    continue
                }
                val logBitrates = DoubleArray(trackBitrates[i].size)
                for (j in trackBitrates[i].indices) {
                    logBitrates[j] =
                        if (trackBitrates[i][j] == Format.NO_VALUE.toLong()) 0.0 else ln(trackBitrates[i][j].toDouble())
                }
                val totalBitrateDiff = logBitrates[logBitrates.size - 1] - logBitrates[0]
                for (j in 0 until logBitrates.size - 1) {
                    val switchBitrate = 0.5 * (logBitrates[j] + logBitrates[j + 1])
                    val switchPoint =
                        if (totalBitrateDiff == 0.0) 1.0 else (switchBitrate - logBitrates[0]) / totalBitrateDiff
                    switchPoints.put(switchPoint, i)
                }
            }
            return ImmutableList.copyOf(switchPoints.values())
        }

        /** Add a checkpoint to the builders. */
        private fun addCheckpoint(
            checkPointBuilders: List<ImmutableList.Builder<AdaptationCheckpoint>?>,
            checkpointBitrates: LongArray,
        ) {
            var totalBitrate: Long = 0
            for (bitrate in checkpointBitrates) {
                totalBitrate += bitrate
            }
            for (i in checkPointBuilders.indices) {
                val builder = checkPointBuilders[i] ?: continue
                builder.add(
                    AdaptationCheckpoint(
                        /* totalBandwidth= */ totalBitrate, /* allocatedBandwidth= */ checkpointBitrates[i],
                    ),
                )
            }
        }
    }

    private val bandwidthMeter: BandwidthMeter
    private val minDurationForQualityIncreaseUs: Long
    private val maxDurationForQualityDecreaseUs: Long
    private val minDurationToRetainAfterDiscardUs: Long
    private val adaptationCheckpoints: ImmutableList<AdaptationCheckpoint>

    private var playbackSpeed: Float = 1f
    private var selectedIndex: Int = 0
    private var reason: Int = C.SELECTION_REASON_UNKNOWN
    private var lastBufferEvaluationMs: Long = C.TIME_UNSET
    private var lastBufferEvaluationMediaChunk: MediaChunk? = null

    /**
     * @param group The [TrackGroup].
     * @param tracks The indices of the selected tracks within the [TrackGroup]. Must not be
     *     empty. May be in any order.
     * @param bandwidthMeter Provides an estimate of the currently available bandwidth.
     */
    constructor(
        group: TrackGroup,
        tracks: IntArray,
        bandwidthMeter: BandwidthMeter,
    ) : this(
        group,
        tracks,
        TrackSelection.TYPE_UNSET,
        bandwidthMeter,
        DEFAULT_MIN_DURATION_FOR_QUALITY_INCREASE_MS.toLong(),
        DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS.toLong(),
        DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS.toLong(),
        DEFAULT_MAX_WIDTH_TO_DISCARD,
        DEFAULT_MAX_HEIGHT_TO_DISCARD,
        DEFAULT_BANDWIDTH_FRACTION,
        DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE,
        /* adaptationCheckpoints= */ ImmutableList.of(),
        Clock.DEFAULT,
    )

    init {
        var minDurationToRetainAfterDiscardMsVar = minDurationToRetainAfterDiscardMs
        if (minDurationToRetainAfterDiscardMsVar < minDurationForQualityIncreaseMs) {
            Log.w(
                TAG,
                "Adjusting minDurationToRetainAfterDiscardMs to be at least minDurationForQualityIncreaseMs",
            )
            minDurationToRetainAfterDiscardMsVar = minDurationForQualityIncreaseMs
        }
        this.bandwidthMeter = bandwidthMeter
        this.minDurationForQualityIncreaseUs = minDurationForQualityIncreaseMs * 1000L
        this.maxDurationForQualityDecreaseUs = maxDurationForQualityDecreaseMs * 1000L
        this.minDurationToRetainAfterDiscardUs = minDurationToRetainAfterDiscardMsVar * 1000L
        this.adaptationCheckpoints = ImmutableList.copyOf(adaptationCheckpoints)
    }

    @CallSuper
    override fun enable() {
        lastBufferEvaluationMs = C.TIME_UNSET
        lastBufferEvaluationMediaChunk = null
    }

    @CallSuper
    override fun disable() {
        // Avoid keeping a reference to a MediaChunk in case it prevents garbage collection.
        lastBufferEvaluationMediaChunk = null
    }

    override fun onPlaybackSpeed(playbackSpeed: Float) {
        this.playbackSpeed = playbackSpeed
    }

    override fun updateSelectedTrack(
        playbackPositionUs: Long,
        bufferedDurationUs: Long,
        availableDurationUs: Long,
        queue: List<MediaChunk?>?,
        mediaChunkIterators: Array<MediaChunkIterator?>?,
    ) {
        val nowMs = clock.elapsedRealtime()
        val chunkDurationUs = getNextChunkDurationUs(mediaChunkIterators ?: emptyArray(), queue ?: emptyList())

        // Make initial selection
        if (reason == C.SELECTION_REASON_UNKNOWN) {
            reason = C.SELECTION_REASON_INITIAL
            selectedIndex = determineIdealSelectedIndex(nowMs, chunkDurationUs)
            return
        }

        var previousSelectedIndex = selectedIndex
        val previousReason = reason
        val nonNullQueue = queue ?: emptyList()
        val formatIndexOfPreviousChunk =
            if (nonNullQueue.isEmpty()) C.INDEX_UNSET else indexOf(Iterables.getLast(nonNullQueue)!!.trackFormat)
        if (formatIndexOfPreviousChunk != C.INDEX_UNSET) {
            previousSelectedIndex = formatIndexOfPreviousChunk
            reason = Iterables.getLast(nonNullQueue)!!.trackSelectionReason
        }
        var newSelectedIndex = determineIdealSelectedIndex(nowMs, chunkDurationUs)
        if (!isBlacklisted(previousSelectedIndex, nowMs)) {
            // Revert back to the previous selection if conditions are not suitable for switching.
            val currentFormat = checkNotNull(getFormat(previousSelectedIndex))!!
            val selectedFormat = checkNotNull(getFormat(newSelectedIndex))!!
            val minDurationForQualityIncreaseUs =
                minDurationForQualityIncreaseUs(availableDurationUs, chunkDurationUs)
            if (selectedFormat.bitrate > currentFormat.bitrate &&
                bufferedDurationUs < minDurationForQualityIncreaseUs
            ) {
                // The selected track is a higher quality, but we have insufficient buffer to safely switch
                // up. Defer switching up for now.
                newSelectedIndex = previousSelectedIndex
            } else if (selectedFormat.bitrate < currentFormat.bitrate &&
                bufferedDurationUs >= maxDurationForQualityDecreaseUs
            ) {
                // The selected track is a lower quality, but we have sufficient buffer to defer switching
                // down for now.
                newSelectedIndex = previousSelectedIndex
            }
        }
        // If we adapted, update the trigger.
        reason =
            if (newSelectedIndex == previousSelectedIndex) previousReason else C.SELECTION_REASON_ADAPTIVE
        selectedIndex = newSelectedIndex
    }

    override fun getSelectedIndex(): Int {
        return selectedIndex
    }

    override fun getSelectionReason(): Int {
        return reason
    }

    override fun getSelectionData(): Any? {
        return null
    }

    override fun evaluateQueueSize(playbackPositionUs: Long, queue: List<MediaChunk?>?): Int {
        val nowMs = clock.elapsedRealtime()
        val nonNullQueue = queue ?: emptyList()
        if (!shouldEvaluateQueueSize(nowMs, nonNullQueue)) {
            return nonNullQueue.size
        }
        lastBufferEvaluationMs = nowMs
        lastBufferEvaluationMediaChunk = if (nonNullQueue.isEmpty()) null else Iterables.getLast(nonNullQueue)

        if (nonNullQueue.isEmpty()) {
            return 0
        }
        val queueSize = nonNullQueue.size
        val lastChunk = nonNullQueue[queueSize - 1]!!
        val playoutBufferedDurationBeforeLastChunkUs =
            Util.getPlayoutDurationForMediaDuration(
                lastChunk.startTimeUs - playbackPositionUs, playbackSpeed
            )
        val minDurationToRetainAfterDiscardUs = minDurationToRetainAfterDiscardUs
        if (playoutBufferedDurationBeforeLastChunkUs < minDurationToRetainAfterDiscardUs) {
            return queueSize
        }
        val idealSelectedIndex = determineIdealSelectedIndex(nowMs, getLastChunkDurationUs(nonNullQueue))
        val idealFormat = checkNotNull(getFormat(idealSelectedIndex))!!
        // If chunks contain video, discard from the first chunk after minDurationToRetainAfterDiscardUs
        // whose resolution and bitrate are both lower than the ideal track, and whose width and height
        // are less than or equal to maxWidthToDiscard and maxHeightToDiscard respectively.
        for (i in 0 until queueSize) {
            val chunk = nonNullQueue[i] ?: continue
            val format = chunk.trackFormat ?: continue
            val mediaDurationBeforeThisChunkUs = chunk.startTimeUs - playbackPositionUs
            val playoutDurationBeforeThisChunkUs =
                Util.getPlayoutDurationForMediaDuration(mediaDurationBeforeThisChunkUs, playbackSpeed)
            if (playoutDurationBeforeThisChunkUs >= minDurationToRetainAfterDiscardUs &&
                format.bitrate < idealFormat.bitrate &&
                format.height != Format.NO_VALUE &&
                format.height <= maxHeightToDiscard &&
                format.width != Format.NO_VALUE &&
                format.width <= maxWidthToDiscard &&
                format.height < idealFormat.height
            ) {
                return i
            }
        }
        return queueSize
    }

    /**
     * Called when updating the selected track to determine whether a candidate track can be selected.
     */
    protected open fun canSelectFormat(format: Format, trackBitrate: Int, effectiveBitrate: Long): Boolean {
        return trackBitrate <= effectiveBitrate
    }

    /**
     * Called from [evaluateQueueSize] to determine whether an evaluation should be performed.
     */
    protected open fun shouldEvaluateQueueSize(nowMs: Long, queue: List<MediaChunk?>): Boolean {
        return lastBufferEvaluationMs == C.TIME_UNSET ||
            nowMs - lastBufferEvaluationMs >= MIN_TIME_BETWEEN_BUFFER_REEVALUTATION_MS ||
            (queue.isNotEmpty() && Iterables.getLast(queue) != lastBufferEvaluationMediaChunk)
    }

    /**
     * Called from [evaluateQueueSize] to determine the minimum duration of buffer
     * to retain after discarding chunks.
     */
    protected open fun getMinDurationToRetainAfterDiscardUs(): Long {
        return minDurationToRetainAfterDiscardUs
    }

    private fun determineIdealSelectedIndex(nowMs: Long, chunkDurationUs: Long): Int {
        val effectiveBitrate = getAllocatedBandwidth(chunkDurationUs)
        var lowestBitrateAllowedIndex = 0
        for (i in 0 until length) {
            if (nowMs == Long.MIN_VALUE || !isBlacklisted(i, nowMs)) {
                val format = checkNotNull(getFormat(i))!!
                if (canSelectFormat(format, format.bitrate, effectiveBitrate)) {
                    return i
                } else {
                    lowestBitrateAllowedIndex = i
                }
            }
        }
        return lowestBitrateAllowedIndex
    }

    private fun minDurationForQualityIncreaseUs(availableDurationUs: Long, chunkDurationUs: Long): Long {
        var adjustedAvailableDurationUs = availableDurationUs
        if (adjustedAvailableDurationUs == C.TIME_UNSET) {
            // We are not in a live stream. Use the configured value.
            return minDurationForQualityIncreaseUs
        }
        if (chunkDurationUs != C.TIME_UNSET) {
            adjustedAvailableDurationUs -= chunkDurationUs
        }
        val adjustedMinDurationForQualityIncreaseUs =
            (adjustedAvailableDurationUs * bufferedFractionToLiveEdgeForQualityIncrease).toLong()
        return min(adjustedMinDurationForQualityIncreaseUs, minDurationForQualityIncreaseUs)
    }

    private fun getNextChunkDurationUs(
        mediaChunkIterators: Array<MediaChunkIterator?>,
        queue: List<MediaChunk?>,
    ): Long {
        if (selectedIndex < mediaChunkIterators.size) {
            val iterator = mediaChunkIterators[selectedIndex]
            if (iterator != null && iterator.next()) {
                return iterator.getChunkEndTimeUs() - iterator.getChunkStartTimeUs()
            }
        }
        for (iterator in mediaChunkIterators) {
            if (iterator != null && iterator.next()) {
                return iterator.getChunkEndTimeUs() - iterator.getChunkStartTimeUs()
            }
        }
        return getLastChunkDurationUs(queue)
    }

    private fun getLastChunkDurationUs(queue: List<MediaChunk?>): Long {
        if (queue.isEmpty()) {
            return C.TIME_UNSET
        }
        val lastChunk = Iterables.getLast(queue) ?: return C.TIME_UNSET
        return if (lastChunk.startTimeUs != C.TIME_UNSET && lastChunk.endTimeUs != C.TIME_UNSET) {
            lastChunk.endTimeUs - lastChunk.startTimeUs
        } else {
            C.TIME_UNSET
        }
    }

    private fun getAllocatedBandwidth(chunkDurationUs: Long): Long {
        val totalBandwidth = getTotalAllocatableBandwidth(chunkDurationUs)
        if (adaptationCheckpoints.isEmpty()) {
            return totalBandwidth
        }
        var nextIndex = 1
        while (nextIndex < adaptationCheckpoints.size - 1 &&
            adaptationCheckpoints[nextIndex].totalBandwidth < totalBandwidth
        ) {
            nextIndex++
        }
        val previous = adaptationCheckpoints[nextIndex - 1]
        val next = adaptationCheckpoints[nextIndex]
        val fractionBetweenCheckpoints =
            (totalBandwidth - previous.totalBandwidth).toFloat() /
                (next.totalBandwidth - previous.totalBandwidth)
        return previous.allocatedBandwidth +
            (fractionBetweenCheckpoints * (next.allocatedBandwidth - previous.allocatedBandwidth)).toLong()
    }

    private fun getTotalAllocatableBandwidth(chunkDurationUs: Long): Long {
        val cautiousBandwidthEstimate =
            (bandwidthMeter.getBitrateEstimate() * bandwidthFraction).toLong()
        val timeToFirstByteEstimateUs = bandwidthMeter.getTimeToFirstByteEstimateUs()
        if (timeToFirstByteEstimateUs == C.TIME_UNSET || chunkDurationUs == C.TIME_UNSET) {
            return (cautiousBandwidthEstimate / playbackSpeed).toLong()
        }
        val availableTimeToLoadUs =
            max(chunkDurationUs / playbackSpeed - timeToFirstByteEstimateUs, 0f)
        return (cautiousBandwidthEstimate * availableTimeToLoadUs / chunkDurationUs).toLong()
    }

    /** Checkpoint to determine allocated bandwidth. */
    class AdaptationCheckpoint(
        /** Total bandwidth in bits per second at which this checkpoint applies. */
        @JvmField val totalBandwidth: Long,
        /** Allocated bandwidth at this checkpoint in bits per second. */
        @JvmField val allocatedBandwidth: Long,
    ) {

        override fun equals(other: Any?): Boolean {
            if (this === other) {
                return true
            }
            if (other !is AdaptationCheckpoint) {
                return false
            }
            return totalBandwidth == other.totalBandwidth && allocatedBandwidth == other.allocatedBandwidth
        }

        override fun hashCode(): Int {
            return 31 * totalBandwidth.toInt() + allocatedBandwidth.toInt()
        }
    }
}
