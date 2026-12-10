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
package com.google.android.exoplayer2.text

import androidx.annotation.IntDef
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.common.collect.ImmutableList
import java.util.ArrayDeque
import java.util.Deque

/**
 * A [SubtitleDecoder] that decodes subtitle samples of type
 * [com.google.android.exoplayer2.util.MimeTypes.TEXT_EXOPLAYER_CUES].
 */
class ExoplayerCuesDecoder : SubtitleDecoder {

    @Target(AnnotationTarget.TYPE, AnnotationTarget.PROPERTY, AnnotationTarget.VALUE_PARAMETER)
    @Retention(AnnotationRetention.SOURCE)
    @IntDef(INPUT_BUFFER_AVAILABLE, INPUT_BUFFER_DEQUEUED, INPUT_BUFFER_QUEUED)
    private annotation class InputBufferState

    private companion object {
        private const val INPUT_BUFFER_AVAILABLE = 0
        private const val INPUT_BUFFER_DEQUEUED = 1
        private const val INPUT_BUFFER_QUEUED = 2

        private const val OUTPUT_BUFFERS_COUNT = 2
    }

    private val cueDecoder: CueDecoder = CueDecoder()
    private val inputBuffer: SubtitleInputBuffer = SubtitleInputBuffer()
    private val availableOutputBuffers: Deque<SubtitleOutputBuffer> = ArrayDeque()

    @InputBufferState
    private var inputBufferState: Int = INPUT_BUFFER_AVAILABLE
    private var released: Boolean = false

    init {
        repeat(OUTPUT_BUFFERS_COUNT) {
            availableOutputBuffers.addFirst(
                object : SubtitleOutputBuffer() {
                    override fun release() {
                        this@ExoplayerCuesDecoder.releaseOutputBuffer(this)
                    }
                }
            )
        }
    }

    override fun getName(): String {
        return "ExoplayerCuesDecoder"
    }

    @Throws(SubtitleDecoderException::class)
    override fun dequeueInputBuffer(): SubtitleInputBuffer? {
        checkState(!released)
        if (inputBufferState != INPUT_BUFFER_AVAILABLE) {
            return null
        }
        inputBufferState = INPUT_BUFFER_DEQUEUED
        return inputBuffer
    }

    @Throws(SubtitleDecoderException::class)
    override fun queueInputBuffer(inputBuffer: SubtitleInputBuffer?) {
        checkState(!released)
        checkState(inputBufferState == INPUT_BUFFER_DEQUEUED)
        checkArgument(this.inputBuffer === inputBuffer)
        inputBufferState = INPUT_BUFFER_QUEUED
    }

    @Throws(SubtitleDecoderException::class)
    override fun dequeueOutputBuffer(): SubtitleOutputBuffer? {
        checkState(!released)
        if ((inputBufferState != INPUT_BUFFER_QUEUED) || availableOutputBuffers.isEmpty()) {
            return null
        }
        val outputBuffer = availableOutputBuffers.removeFirst()
        if (inputBuffer.isEndOfStream) {
            outputBuffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
        } else {
            val subtitle =
                SingleEventSubtitle(
                    inputBuffer.timeUs, cueDecoder.decode(checkNotNull(inputBuffer.data)!!.array())
                )
            outputBuffer.setContent(inputBuffer.timeUs, subtitle, /* subsampleOffsetUs= */ 0)
        }
        inputBuffer.clear()
        inputBufferState = INPUT_BUFFER_AVAILABLE
        return outputBuffer
    }

    override fun flush() {
        checkState(!released)
        inputBuffer.clear()
        inputBufferState = INPUT_BUFFER_AVAILABLE
    }

    override fun release() {
        released = true
    }

    override fun setPositionUs(positionUs: Long) {
        // Do nothing
    }

    private fun releaseOutputBuffer(outputBuffer: SubtitleOutputBuffer) {
        checkState(availableOutputBuffers.size < OUTPUT_BUFFERS_COUNT)
        checkArgument(!availableOutputBuffers.contains(outputBuffer))
        outputBuffer.clear()
        availableOutputBuffers.addFirst(outputBuffer)
    }

    private class SingleEventSubtitle(
        private val timeUs: Long,
        private val cues: ImmutableList<Cue>
    ) : Subtitle {

        override fun getNextEventTimeIndex(timeUs: Long): Int {
            return if (this.timeUs > timeUs) 0 else C.INDEX_UNSET
        }

        override fun getEventTimeCount(): Int {
            return 1
        }

        override fun getEventTime(index: Int): Long {
            checkArgument(index == 0)
            return timeUs
        }

        override fun getCues(timeUs: Long): List<Cue> {
            return if (timeUs >= this.timeUs) cues else ImmutableList.of()
        }
    }
}
