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

import android.os.Looper
import androidx.annotation.CallSuper
import androidx.annotation.GuardedBy
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.FormatHolder
import com.google.android.exoplayer2.analytics.PlayerId
import com.google.android.exoplayer2.decoder.DecoderInputBuffer
import com.google.android.exoplayer2.drm.DrmSession
import com.google.android.exoplayer2.drm.DrmSessionEventListener
import com.google.android.exoplayer2.drm.DrmSessionManager
import com.google.android.exoplayer2.drm.DrmSessionManager.DrmSessionReference
import com.google.android.exoplayer2.extractor.TrackOutput
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.DataReader
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Assertions.checkStateNotNull
import com.google.android.exoplayer2.util.Consumer
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.ParsableByteArray
import com.google.android.exoplayer2.util.Util
import java.io.IOException
import kotlin.math.max

/** A queue of media samples. */
open class SampleQueue protected constructor(
    allocator: Allocator,
    private val drmSessionManager: DrmSessionManager?,
    private val drmEventDispatcher: DrmSessionEventListener.EventDispatcher?,
) : TrackOutput {

    /** A listener for changes to the upstream format. */
    fun interface UpstreamFormatChangedListener {
        fun onUpstreamFormatChanged(format: Format)
    }

    private val sampleDataQueue: SampleDataQueue = SampleDataQueue(allocator)
    private val extrasHolder: SampleExtrasHolder = SampleExtrasHolder()
    private val sharedSampleMetadata: SpannedData<SharedSampleMetadata> =
        SpannedData(object : Consumer<SharedSampleMetadata> {
            override fun accept(t: SharedSampleMetadata) {
                t.drmSessionReference.release()
            }
        })

    private var upstreamFormatChangeListener: UpstreamFormatChangedListener? = null

    private var downstreamFormat: Format? = null
    private var currentDrmSession: DrmSession? = null

    private var capacity: Int = SAMPLE_CAPACITY_INCREMENT
    private var sourceIds: IntArray = IntArray(capacity)
    private var offsets: LongArray = LongArray(capacity)
    private var sizes: IntArray = IntArray(capacity)
    private var flags: IntArray = IntArray(capacity)
    private var timesUs: LongArray = LongArray(capacity)
    private var cryptoDatas: Array<TrackOutput.CryptoData?> = arrayOfNulls(capacity)

    private var length: Int = 0
    private var absoluteFirstIndex: Int = 0
    private var relativeFirstIndex: Int = 0
    private var readPosition: Int = 0

    private var startTimeUs: Long = Long.MIN_VALUE
    private var largestDiscardedTimestampUs: Long = Long.MIN_VALUE
    private var largestQueuedTimestampUs: Long = Long.MIN_VALUE
    private var isLastSampleQueued: Boolean = false
    private var upstreamKeyframeRequired: Boolean = true
    private var upstreamFormatRequired: Boolean = true
    private var upstreamFormatAdjustmentRequired: Boolean = false
    private var unadjustedUpstreamFormat: Format? = null
    private var upstreamFormat: Format? = null
    private var upstreamSourceId: Int = 0
    private var upstreamAllSamplesAreSyncSamples: Boolean = false
    private var loggedUnexpectedNonSyncSample: Boolean = false

    private var sampleOffsetUs: Long = 0
    private var pendingSplice: Boolean = false

    @CallSuper
    open fun release() {
        reset(/* resetUpstreamFormat= */ true)
        releaseDrmSessionReferences()
    }

    fun reset() {
        reset(/* resetUpstreamFormat= */ false)
    }

    @CallSuper
    open fun reset(resetUpstreamFormat: Boolean) {
        sampleDataQueue.reset()
        length = 0
        absoluteFirstIndex = 0
        relativeFirstIndex = 0
        readPosition = 0
        upstreamKeyframeRequired = true
        startTimeUs = Long.MIN_VALUE
        largestDiscardedTimestampUs = Long.MIN_VALUE
        largestQueuedTimestampUs = Long.MIN_VALUE
        isLastSampleQueued = false
        sharedSampleMetadata.clear()
        if (resetUpstreamFormat) {
            unadjustedUpstreamFormat = null
            upstreamFormat = null
            upstreamFormatRequired = true
        }
    }

    fun setStartTimeUs(startTimeUs: Long) {
        this.startTimeUs = startTimeUs
    }

    fun sourceId(sourceId: Int) {
        upstreamSourceId = sourceId
    }

    fun splice() {
        pendingSplice = true
    }

    fun getWriteIndex(): Int {
        return absoluteFirstIndex + length
    }

    fun discardUpstreamSamples(discardFromIndex: Int) {
        sampleDataQueue.discardUpstreamSampleBytes(discardUpstreamSampleMetadata(discardFromIndex))
    }

    fun discardUpstreamFrom(timeUs: Long) {
        if (length == 0) {
            return
        }
        checkArgument(timeUs > getLargestReadTimestampUs())
        val retainCount = countUnreadSamplesBefore(timeUs)
        discardUpstreamSamples(absoluteFirstIndex + retainCount)
    }

    @CallSuper
    open fun preRelease() {
        discardToEnd()
        releaseDrmSessionReferences()
    }

    @CallSuper
    @Throws(IOException::class)
    open fun maybeThrowError() {
        if (currentDrmSession != null && currentDrmSession!!.getState() == DrmSession.STATE_ERROR) {
            throw currentDrmSession!!.getError()!!
        }
    }

    fun getFirstIndex(): Int {
        return absoluteFirstIndex
    }

    fun getReadIndex(): Int {
        return absoluteFirstIndex + readPosition
    }

    @Synchronized
    fun peekSourceId(): Int {
        val relativeReadIndex = getRelativeIndex(readPosition)
        return if (hasNextSample()) sourceIds[relativeReadIndex] else upstreamSourceId
    }

    @Synchronized
    fun getUpstreamFormat(): Format? {
        return if (upstreamFormatRequired) null else upstreamFormat
    }

    @Synchronized
    fun getLargestQueuedTimestampUs(): Long {
        return largestQueuedTimestampUs
    }

    @Synchronized
    fun getLargestReadTimestampUs(): Long {
        return max(largestDiscardedTimestampUs, getLargestTimestamp(readPosition))
    }

    @Synchronized
    fun isLastSampleQueued(): Boolean {
        return isLastSampleQueued
    }

    @Synchronized
    fun getFirstTimestampUs(): Long {
        return if (length == 0) Long.MIN_VALUE else timesUs[relativeFirstIndex]
    }

    @CallSuper
    @Synchronized
    open fun isReady(loadingFinished: Boolean): Boolean {
        if (!hasNextSample()) {
            return loadingFinished ||
                isLastSampleQueued ||
                (upstreamFormat != null && upstreamFormat != downstreamFormat)
        }
        if (sharedSampleMetadata.get(getReadIndex()).format != downstreamFormat) {
            return true
        }
        return mayReadSample(getRelativeIndex(readPosition))
    }

    @CallSuper
    open fun read(
        formatHolder: FormatHolder,
        buffer: DecoderInputBuffer,
        readFlags: Int,
        loadingFinished: Boolean,
    ): Int {
        val result =
            peekSampleMetadata(
                formatHolder,
                buffer,
                /* formatRequired= */ (readFlags and SampleStream.FLAG_REQUIRE_FORMAT) != 0,
                loadingFinished,
                extrasHolder,
            )
        if (result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream) {
            val peek = (readFlags and SampleStream.FLAG_PEEK) != 0
            if ((readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA) == 0) {
                if (peek) {
                    sampleDataQueue.peekToBuffer(buffer, extrasHolder)
                } else {
                    sampleDataQueue.readToBuffer(buffer, extrasHolder)
                }
            }
            if (!peek) {
                readPosition++
            }
        }
        return result
    }

    @Synchronized
    fun seekTo(sampleIndex: Int): Boolean {
        rewind()
        if (sampleIndex < absoluteFirstIndex || sampleIndex > absoluteFirstIndex + length) {
            return false
        }
        startTimeUs = Long.MIN_VALUE
        readPosition = sampleIndex - absoluteFirstIndex
        return true
    }

    @Synchronized
    fun seekTo(timeUs: Long, allowTimeBeyondBuffer: Boolean): Boolean {
        rewind()
        val relativeReadIndex = getRelativeIndex(readPosition)
        if (!hasNextSample() ||
            timeUs < timesUs[relativeReadIndex] ||
            (timeUs > largestQueuedTimestampUs && !allowTimeBeyondBuffer)
        ) {
            return false
        }
        val offset = findSampleBefore(relativeReadIndex, length - readPosition, timeUs, /* keyframe= */ true)
        if (offset == -1) {
            return false
        }
        startTimeUs = timeUs
        readPosition += offset
        return true
    }

    @Synchronized
    fun getSkipCount(timeUs: Long, allowEndOfQueue: Boolean): Int {
        val relativeReadIndex = getRelativeIndex(readPosition)
        if (!hasNextSample() || timeUs < timesUs[relativeReadIndex]) {
            return 0
        }
        if (timeUs > largestQueuedTimestampUs && allowEndOfQueue) {
            return length - readPosition
        }
        val offset = findSampleBefore(relativeReadIndex, length - readPosition, timeUs, /* keyframe= */ true)
        return if (offset == -1) 0 else offset
    }

    @Synchronized
    fun skip(count: Int) {
        checkArgument(count >= 0 && readPosition + count <= length)
        readPosition += count
    }

    fun discardTo(timeUs: Long, toKeyframe: Boolean, stopAtReadPosition: Boolean) {
        sampleDataQueue.discardDownstreamTo(discardSampleMetadataTo(timeUs, toKeyframe, stopAtReadPosition))
    }

    fun discardToRead() {
        sampleDataQueue.discardDownstreamTo(discardSampleMetadataToRead())
    }

    fun discardToEnd() {
        sampleDataQueue.discardDownstreamTo(discardSampleMetadataToEnd())
    }

    fun setSampleOffsetUs(sampleOffsetUs: Long) {
        if (this.sampleOffsetUs != sampleOffsetUs) {
            this.sampleOffsetUs = sampleOffsetUs
            invalidateUpstreamFormatAdjustment()
        }
    }

    fun setUpstreamFormatChangeListener(listener: UpstreamFormatChangedListener?) {
        upstreamFormatChangeListener = listener
    }

    override fun format(format: Format?) {
        val validFormat = checkNotNull(format)!!
        val adjustedUpstreamFormat = getAdjustedUpstreamFormat(validFormat)
        upstreamFormatAdjustmentRequired = false
        unadjustedUpstreamFormat = validFormat
        val upstreamFormatChanged = setUpstreamFormat(adjustedUpstreamFormat)
        if (upstreamFormatChangeListener != null && upstreamFormatChanged) {
            upstreamFormatChangeListener!!.onUpstreamFormatChanged(adjustedUpstreamFormat)
        }
    }

    @Throws(IOException::class)
    override fun sampleData(
        input: DataReader?,
        length: Int,
        allowEndOfInput: Boolean,
        sampleDataPart: Int,
    ): Int {
        return sampleDataQueue.sampleData(input!!, length, allowEndOfInput)
    }

    override fun sampleData(data: ParsableByteArray?, length: Int, sampleDataPart: Int) {
        sampleDataQueue.sampleData(data!!, length)
    }

    override fun sampleMetadata(
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoData: TrackOutput.CryptoData?,
    ) {
        var sampleTimeUs = timeUs
        var sampleFlags = flags
        if (upstreamFormatAdjustmentRequired) {
            format(checkStateNotNull(unadjustedUpstreamFormat))
        }

        val isKeyframe = (sampleFlags and C.BUFFER_FLAG_KEY_FRAME) != 0
        if (upstreamKeyframeRequired) {
            if (!isKeyframe) {
                return
            }
            upstreamKeyframeRequired = false
        }

        sampleTimeUs += sampleOffsetUs
        if (upstreamAllSamplesAreSyncSamples) {
            if (sampleTimeUs < startTimeUs) {
                return
            }
            if ((sampleFlags and C.BUFFER_FLAG_KEY_FRAME) == 0) {
                if (!loggedUnexpectedNonSyncSample) {
                    Log.w(TAG, "Overriding unexpected non-sync sample for format: $upstreamFormat")
                    loggedUnexpectedNonSyncSample = true
                }
                sampleFlags = sampleFlags or C.BUFFER_FLAG_KEY_FRAME
            }
        }
        if (pendingSplice) {
            if (!isKeyframe || !attemptSplice(sampleTimeUs)) {
                return
            }
            pendingSplice = false
        }

        val absoluteOffset = sampleDataQueue.totalBytesWritten - size - offset
        commitSample(sampleTimeUs, sampleFlags, absoluteOffset, size, cryptoData)
    }

    protected fun invalidateUpstreamFormatAdjustment() {
        upstreamFormatAdjustmentRequired = true
    }

    @CallSuper
    protected open fun getAdjustedUpstreamFormat(format: Format): Format {
        var adjustedFormat = format
        if (sampleOffsetUs != 0L && adjustedFormat.subsampleOffsetUs != Format.OFFSET_SAMPLE_RELATIVE) {
            adjustedFormat =
                adjustedFormat
                    .buildUpon()
                    .setSubsampleOffsetUs(adjustedFormat.subsampleOffsetUs + sampleOffsetUs)
                    .build()
        }
        return adjustedFormat
    }

    @Synchronized
    private fun rewind() {
        readPosition = 0
        sampleDataQueue.rewind()
    }

    @Synchronized
    private fun peekSampleMetadata(
        formatHolder: FormatHolder,
        buffer: DecoderInputBuffer,
        formatRequired: Boolean,
        loadingFinished: Boolean,
        extrasHolder: SampleExtrasHolder,
    ): Int {
        buffer.waitingForKeys = false
        if (!hasNextSample()) {
            if (loadingFinished || isLastSampleQueued) {
                buffer.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
                return C.RESULT_BUFFER_READ
            } else if (upstreamFormat != null && (formatRequired || upstreamFormat != downstreamFormat)) {
                onFormatResult(checkNotNull(upstreamFormat)!!, formatHolder)
                return C.RESULT_FORMAT_READ
            } else {
                return C.RESULT_NOTHING_READ
            }
        }

        val format = sharedSampleMetadata.get(getReadIndex()).format
        if (formatRequired || format != downstreamFormat) {
            onFormatResult(format, formatHolder)
            return C.RESULT_FORMAT_READ
        }

        val relativeReadIndex = getRelativeIndex(readPosition)
        if (!mayReadSample(relativeReadIndex)) {
            buffer.waitingForKeys = true
            return C.RESULT_NOTHING_READ
        }

        buffer.setFlags(flags[relativeReadIndex])
        buffer.timeUs = timesUs[relativeReadIndex]
        if (buffer.timeUs < startTimeUs) {
            buffer.addFlag(C.BUFFER_FLAG_DECODE_ONLY)
        }
        extrasHolder.size = sizes[relativeReadIndex]
        extrasHolder.offset = offsets[relativeReadIndex]
        extrasHolder.cryptoData = cryptoDatas[relativeReadIndex]

        return C.RESULT_BUFFER_READ
    }

    @Synchronized
    private fun setUpstreamFormat(format: Format): Boolean {
        upstreamFormatRequired = false
        if (Util.areEqual(format, upstreamFormat)) {
            return false
        }

        if (!sharedSampleMetadata.isEmpty() &&
            sharedSampleMetadata.getEndValue().format == format
        ) {
            upstreamFormat = sharedSampleMetadata.getEndValue().format
        } else {
            upstreamFormat = format
        }
        upstreamAllSamplesAreSyncSamples =
            MimeTypes.allSamplesAreSyncSamples(upstreamFormat!!.sampleMimeType, upstreamFormat!!.codecs)
        loggedUnexpectedNonSyncSample = false
        return true
    }

    @Synchronized
    private fun discardSampleMetadataTo(
        timeUs: Long,
        toKeyframe: Boolean,
        stopAtReadPosition: Boolean,
    ): Long {
        if (length == 0 || timeUs < timesUs[relativeFirstIndex]) {
            return C.POSITION_UNSET.toLong()
        }
        val searchLength = if (stopAtReadPosition && readPosition != length) readPosition + 1 else length
        val discardCount = findSampleBefore(relativeFirstIndex, searchLength, timeUs, toKeyframe)
        if (discardCount == -1) {
            return C.POSITION_UNSET.toLong()
        }
        return discardSamples(discardCount)
    }

    @Synchronized
    fun discardSampleMetadataToRead(): Long {
        if (readPosition == 0) {
            return C.POSITION_UNSET.toLong()
        }
        return discardSamples(readPosition)
    }

    @Synchronized
    private fun discardSampleMetadataToEnd(): Long {
        if (length == 0) {
            return C.POSITION_UNSET.toLong()
        }
        return discardSamples(length)
    }

    private fun releaseDrmSessionReferences() {
        if (currentDrmSession != null) {
            currentDrmSession!!.release(drmEventDispatcher)
            currentDrmSession = null
            downstreamFormat = null
        }
    }

    @Synchronized
    private fun commitSample(
        timeUs: Long,
        sampleFlags: Int,
        offset: Long,
        size: Int,
        cryptoData: TrackOutput.CryptoData?,
    ) {
        if (length > 0) {
            val previousSampleRelativeIndex = getRelativeIndex(length - 1)
            checkArgument(
                offsets[previousSampleRelativeIndex] + sizes[previousSampleRelativeIndex] <= offset,
            )
        }

        isLastSampleQueued = (sampleFlags and C.BUFFER_FLAG_LAST_SAMPLE) != 0
        largestQueuedTimestampUs = max(largestQueuedTimestampUs, timeUs)

        val relativeEndIndex = getRelativeIndex(length)
        timesUs[relativeEndIndex] = timeUs
        offsets[relativeEndIndex] = offset
        sizes[relativeEndIndex] = size
        flags[relativeEndIndex] = sampleFlags
        cryptoDatas[relativeEndIndex] = cryptoData
        sourceIds[relativeEndIndex] = upstreamSourceId

        if (sharedSampleMetadata.isEmpty() ||
            sharedSampleMetadata.getEndValue().format != upstreamFormat
        ) {
            val drmSessionReference: DrmSessionReference =
                if (drmSessionManager != null) {
                    drmSessionManager.preacquireSession(drmEventDispatcher!!, checkNotNull(upstreamFormat)!!)!!
                } else {
                    DrmSessionReference.EMPTY
                }

            sharedSampleMetadata.appendSpan(
                getWriteIndex(),
                SharedSampleMetadata(checkNotNull(upstreamFormat)!!, drmSessionReference),
            )
        }

        length++
        if (length == capacity) {
            val newCapacity = capacity + SAMPLE_CAPACITY_INCREMENT
            val newSourceIds = IntArray(newCapacity)
            val newOffsets = LongArray(newCapacity)
            val newTimesUs = LongArray(newCapacity)
            val newFlags = IntArray(newCapacity)
            val newSizes = IntArray(newCapacity)
            val newCryptoDatas = arrayOfNulls<TrackOutput.CryptoData>(newCapacity)
            val beforeWrap = capacity - relativeFirstIndex
            System.arraycopy(offsets, relativeFirstIndex, newOffsets, 0, beforeWrap)
            System.arraycopy(timesUs, relativeFirstIndex, newTimesUs, 0, beforeWrap)
            System.arraycopy(flags, relativeFirstIndex, newFlags, 0, beforeWrap)
            System.arraycopy(sizes, relativeFirstIndex, newSizes, 0, beforeWrap)
            System.arraycopy(cryptoDatas, relativeFirstIndex, newCryptoDatas, 0, beforeWrap)
            System.arraycopy(sourceIds, relativeFirstIndex, newSourceIds, 0, beforeWrap)
            val afterWrap = relativeFirstIndex
            System.arraycopy(offsets, 0, newOffsets, beforeWrap, afterWrap)
            System.arraycopy(timesUs, 0, newTimesUs, beforeWrap, afterWrap)
            System.arraycopy(flags, 0, newFlags, beforeWrap, afterWrap)
            System.arraycopy(sizes, 0, newSizes, beforeWrap, afterWrap)
            System.arraycopy(cryptoDatas, 0, newCryptoDatas, beforeWrap, afterWrap)
            System.arraycopy(sourceIds, 0, newSourceIds, beforeWrap, afterWrap)
            offsets = newOffsets
            timesUs = newTimesUs
            flags = newFlags
            sizes = newSizes
            cryptoDatas = newCryptoDatas
            sourceIds = newSourceIds
            relativeFirstIndex = 0
            capacity = newCapacity
        }
    }

    @Synchronized
    private fun attemptSplice(timeUs: Long): Boolean {
        if (length == 0) {
            return timeUs > largestDiscardedTimestampUs
        }
        if (getLargestReadTimestampUs() >= timeUs) {
            return false
        }
        val retainCount = countUnreadSamplesBefore(timeUs)
        discardUpstreamSampleMetadata(absoluteFirstIndex + retainCount)
        return true
    }

    private fun discardUpstreamSampleMetadata(discardFromIndex: Int): Long {
        val discardCount = getWriteIndex() - discardFromIndex
        checkArgument(0 <= discardCount && discardCount <= (length - readPosition))
        length -= discardCount
        largestQueuedTimestampUs = max(largestDiscardedTimestampUs, getLargestTimestamp(length))
        isLastSampleQueued = discardCount == 0 && isLastSampleQueued
        sharedSampleMetadata.discardFrom(discardFromIndex)
        if (length != 0) {
            val relativeLastWriteIndex = getRelativeIndex(length - 1)
            return offsets[relativeLastWriteIndex] + sizes[relativeLastWriteIndex]
        }
        return 0
    }

    private fun hasNextSample(): Boolean {
        return readPosition != length
    }

    private fun onFormatResult(newFormat: Format, outputFormatHolder: FormatHolder) {
        val isFirstFormat = downstreamFormat == null
        val oldDrmInitData = if (isFirstFormat) null else downstreamFormat!!.drmInitData
        downstreamFormat = newFormat
        val newDrmInitData = newFormat.drmInitData

        outputFormatHolder.format =
            if (drmSessionManager != null) {
                newFormat.copyWithCryptoType(drmSessionManager.getCryptoType(newFormat))
            } else {
                newFormat
            }
        outputFormatHolder.drmSession = currentDrmSession
        if (drmSessionManager == null) {
            return
        }
        if (!isFirstFormat && Util.areEqual(oldDrmInitData, newDrmInitData)) {
            return
        }
        val previousSession = currentDrmSession
        currentDrmSession = drmSessionManager.acquireSession(drmEventDispatcher!!, newFormat)
        outputFormatHolder.drmSession = currentDrmSession

        previousSession?.release(drmEventDispatcher)
    }

    private fun mayReadSample(relativeReadIndex: Int): Boolean {
        return currentDrmSession == null ||
            currentDrmSession!!.getState() == DrmSession.STATE_OPENED_WITH_KEYS ||
            ((flags[relativeReadIndex] and C.BUFFER_FLAG_ENCRYPTED) == 0 &&
                currentDrmSession!!.playClearSamplesWithoutKeys())
    }

    private fun findSampleBefore(
        relativeStartIndex: Int,
        length: Int,
        timeUs: Long,
        keyframe: Boolean,
    ): Int {
        var sampleCountToTarget = -1
        var searchIndex = relativeStartIndex
        var i = 0
        while (i < length && timesUs[searchIndex] <= timeUs) {
            if (!keyframe || (flags[searchIndex] and C.BUFFER_FLAG_KEY_FRAME) != 0) {
                sampleCountToTarget = i
                if (timesUs[searchIndex] == timeUs) {
                    break
                }
            }
            searchIndex++
            if (searchIndex == capacity) {
                searchIndex = 0
            }
            i++
        }
        return sampleCountToTarget
    }

    private fun countUnreadSamplesBefore(timeUs: Long): Int {
        var count = length
        var relativeSampleIndex = getRelativeIndex(length - 1)
        while (count > readPosition && timesUs[relativeSampleIndex] >= timeUs) {
            count--
            relativeSampleIndex--
            if (relativeSampleIndex == -1) {
                relativeSampleIndex = capacity - 1
            }
        }
        return count
    }

    @GuardedBy("this")
    private fun discardSamples(discardCount: Int): Long {
        largestDiscardedTimestampUs =
            max(largestDiscardedTimestampUs, getLargestTimestamp(discardCount))
        length -= discardCount
        absoluteFirstIndex += discardCount
        relativeFirstIndex += discardCount
        if (relativeFirstIndex >= capacity) {
            relativeFirstIndex -= capacity
        }
        readPosition -= discardCount
        if (readPosition < 0) {
            readPosition = 0
        }
        sharedSampleMetadata.discardTo(absoluteFirstIndex)

        return if (length == 0) {
            val relativeLastDiscardIndex = (if (relativeFirstIndex == 0) capacity else relativeFirstIndex) - 1
            offsets[relativeLastDiscardIndex] + sizes[relativeLastDiscardIndex]
        } else {
            offsets[relativeFirstIndex]
        }
    }

    private fun getLargestTimestamp(length: Int): Long {
        if (length == 0) {
            return Long.MIN_VALUE
        }
        var largestTimestampUs = Long.MIN_VALUE
        var relativeSampleIndex = getRelativeIndex(length - 1)
        for (i in 0 until length) {
            largestTimestampUs = max(largestTimestampUs, timesUs[relativeSampleIndex])
            if ((flags[relativeSampleIndex] and C.BUFFER_FLAG_KEY_FRAME) != 0) {
                break
            }
            relativeSampleIndex--
            if (relativeSampleIndex == -1) {
                relativeSampleIndex = capacity - 1
            }
        }
        return largestTimestampUs
    }

    private fun getRelativeIndex(offset: Int): Int {
        val relativeIndex = relativeFirstIndex + offset
        return if (relativeIndex < capacity) relativeIndex else relativeIndex - capacity
    }

    class SampleExtrasHolder {
        @JvmField var size: Int = 0
        @JvmField var offset: Long = 0
        @JvmField var cryptoData: TrackOutput.CryptoData? = null
    }

    private class SharedSampleMetadata(
        @JvmField val format: Format,
        @JvmField val drmSessionReference: DrmSessionReference,
    )

    companion object {
        const val SAMPLE_CAPACITY_INCREMENT: Int = 1000
        private const val TAG = "SampleQueue"

        @JvmStatic
        fun createWithoutDrm(allocator: Allocator): SampleQueue {
            return SampleQueue(allocator, /* drmSessionManager= */ null, /* drmEventDispatcher= */ null)
        }

        @JvmStatic
        fun createWithDrm(
            allocator: Allocator,
            drmSessionManager: DrmSessionManager,
            drmEventDispatcher: DrmSessionEventListener.EventDispatcher,
        ): SampleQueue {
            return SampleQueue(
                allocator,
                checkNotNull(drmSessionManager),
                checkNotNull(drmEventDispatcher),
            )
        }

        @Deprecated("Use createWithDrm(Allocator, DrmSessionManager, EventDispatcher) instead.")
        @JvmStatic
        fun createWithDrm(
            allocator: Allocator,
            playbackLooper: Looper,
            drmSessionManager: DrmSessionManager,
            drmEventDispatcher: DrmSessionEventListener.EventDispatcher,
        ): SampleQueue {
            drmSessionManager.setPlayer(playbackLooper, PlayerId.UNSET)
            return SampleQueue(
                allocator,
                checkNotNull(drmSessionManager),
                checkNotNull(drmEventDispatcher),
            )
        }
    }
}
