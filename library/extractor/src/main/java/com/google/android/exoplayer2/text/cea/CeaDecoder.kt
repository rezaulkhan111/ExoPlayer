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
package com.google.android.exoplayer2.text.cea

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.text.Subtitle
import com.google.android.exoplayer2.text.SubtitleDecoder
import com.google.android.exoplayer2.text.SubtitleDecoderException
import com.google.android.exoplayer2.text.SubtitleInputBuffer
import com.google.android.exoplayer2.text.SubtitleOutputBuffer
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkState
import java.util.ArrayDeque
import java.util.PriorityQueue

/** Base class for subtitle parsers for CEA captions. */
abstract class CeaDecoder : SubtitleDecoder {

  private val availableInputBuffers: ArrayDeque<CeaInputBuffer> = ArrayDeque()
  private val availableOutputBuffers: ArrayDeque<SubtitleOutputBuffer> = ArrayDeque()
  private val queuedInputBuffers: PriorityQueue<CeaInputBuffer> = PriorityQueue()

  private var dequeuedInputBuffer: CeaInputBuffer? = null
  private var playbackPositionUs: Long = 0
  private var queuedInputBufferCount: Long = 0

  init {
    for (i in 0 until NUM_INPUT_BUFFERS) {
      availableInputBuffers.add(CeaInputBuffer())
    }
    for (i in 0 until NUM_OUTPUT_BUFFERS) {
      availableOutputBuffers.add(CeaOutputBuffer { outputBuffer -> releaseOutputBuffer(outputBuffer) })
    }
  }

  abstract override fun getName(): String

  override fun setPositionUs(positionUs: Long) {
    playbackPositionUs = positionUs
  }

  @Throws(SubtitleDecoderException::class)
  override fun dequeueInputBuffer(): SubtitleInputBuffer? {
    checkState(dequeuedInputBuffer == null)
    if (availableInputBuffers.isEmpty()) {
      return null
    }
    val buffer = availableInputBuffers.pollFirst()
    dequeuedInputBuffer = buffer
    return buffer
  }

  @Throws(SubtitleDecoderException::class)
  override fun queueInputBuffer(inputBuffer: SubtitleInputBuffer) {
    checkArgument(inputBuffer === dequeuedInputBuffer)
    val ceaInputBuffer = inputBuffer as CeaInputBuffer
    if (ceaInputBuffer.isDecodeOnly()) {
      releaseInputBuffer(ceaInputBuffer)
    } else {
      ceaInputBuffer.queuedInputBufferCount = queuedInputBufferCount++
      queuedInputBuffers.add(ceaInputBuffer)
    }
    dequeuedInputBuffer = null
  }

  @Throws(SubtitleDecoderException::class)
  override fun dequeueOutputBuffer(): SubtitleOutputBuffer? {
    if (availableOutputBuffers.isEmpty()) {
      return null
    }
    while (!queuedInputBuffers.isEmpty()) {
      val peeked = queuedInputBuffers.peek() ?: break
      if (peeked.timeUs > playbackPositionUs) {
        break
      }
      val inputBuffer = checkNotNull(queuedInputBuffers.poll())

      if (inputBuffer.isEndOfStream()) {
        val outputBuffer = checkNotNull(availableOutputBuffers.pollFirst())
        outputBuffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
        releaseInputBuffer(inputBuffer)
        return outputBuffer
      }

      decode(inputBuffer)

      if (isNewSubtitleDataAvailable()) {
        val subtitle = createSubtitle()
        val outputBuffer = checkNotNull(availableOutputBuffers.pollFirst())
        outputBuffer.setContent(inputBuffer.timeUs, subtitle, Format.OFFSET_SAMPLE_RELATIVE)
        releaseInputBuffer(inputBuffer)
        return outputBuffer
      }

      releaseInputBuffer(inputBuffer)
    }
    return null
  }

  private fun releaseInputBuffer(inputBuffer: CeaInputBuffer) {
    inputBuffer.clear()
    availableInputBuffers.add(inputBuffer)
  }

  protected open fun releaseOutputBuffer(outputBuffer: SubtitleOutputBuffer) {
    outputBuffer.clear()
    availableOutputBuffers.add(outputBuffer)
  }

  override fun flush() {
    queuedInputBufferCount = 0
    playbackPositionUs = 0
    while (!queuedInputBuffers.isEmpty()) {
      val inputBuffer = queuedInputBuffers.poll() ?: break
      releaseInputBuffer(inputBuffer)
    }
    val dequeued = dequeuedInputBuffer
    if (dequeued != null) {
      releaseInputBuffer(dequeued)
      dequeuedInputBuffer = null
    }
  }

  override fun release() {
    // Do nothing.
  }

  protected abstract fun isNewSubtitleDataAvailable(): Boolean

  protected abstract fun createSubtitle(): Subtitle

  protected abstract fun decode(inputBuffer: SubtitleInputBuffer)

  protected fun getAvailableOutputBuffer(): SubtitleOutputBuffer? {
    return availableOutputBuffers.pollFirst()
  }

  protected fun getPositionUs(): Long {
    return playbackPositionUs
  }

  private class CeaInputBuffer : SubtitleInputBuffer(), Comparable<CeaInputBuffer> {

    @JvmField var queuedInputBufferCount: Long = 0

    override fun compareTo(other: CeaInputBuffer): Int {
      if (isEndOfStream() != other.isEndOfStream()) {
        return if (isEndOfStream()) 1 else -1
      }
      var delta = timeUs - other.timeUs
      if (delta == 0L) {
        delta = queuedInputBufferCount - other.queuedInputBufferCount
        if (delta == 0L) {
          return 0
        }
      }
      return if (delta > 0) 1 else -1
    }
  }

  private fun interface OutputBufferOwner {
    fun releaseOutputBuffer(outputBuffer: SubtitleOutputBuffer)
  }

  private class CeaOutputBuffer(
      private val owner: OutputBufferOwner
  ) : SubtitleOutputBuffer() {

    override fun release() {
      owner.releaseOutputBuffer(this)
    }
  }

  companion object {
    private const val NUM_INPUT_BUFFERS = 10
    private const val NUM_OUTPUT_BUFFERS = 2
  }
}
