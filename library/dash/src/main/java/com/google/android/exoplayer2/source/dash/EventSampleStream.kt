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
package com.google.android.exoplayer2.source.dash

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.FormatHolder
import com.google.android.exoplayer2.decoder.DecoderInputBuffer
import com.google.android.exoplayer2.metadata.emsg.EventMessageEncoder
import com.google.android.exoplayer2.source.SampleStream
import com.google.android.exoplayer2.source.dash.manifest.EventStream
import com.google.android.exoplayer2.util.Util
import java.io.IOException
import kotlin.math.max

/**
 * A [SampleStream] consisting of serialized [com.google.android.exoplayer2.metadata.emsg.EventMessage]s read from an [EventStream].
 */
internal class EventSampleStream(
    private var eventStream: EventStream,
    private val upstreamFormat: Format,
    private var eventStreamAppendable: Boolean
) : SampleStream {

  private val eventMessageEncoder: EventMessageEncoder = EventMessageEncoder()

  private var eventTimesUs: LongArray = eventStream.presentationTimesUs
  private var isFormatSentDownstream: Boolean = false
  private var currentIndex: Int = 0
  private var pendingSeekPositionUs: Long = C.TIME_UNSET

  fun eventStreamId(): String {
    return eventStream.id()
  }

  fun updateEventStream(eventStream: EventStream, eventStreamAppendable: Boolean) {
    val lastReadPositionUs = if (currentIndex == 0) C.TIME_UNSET else eventTimesUs[currentIndex - 1]

    this.eventStreamAppendable = eventStreamAppendable
    this.eventStream = eventStream
    this.eventTimesUs = eventStream.presentationTimesUs
    if (pendingSeekPositionUs != C.TIME_UNSET) {
      seekToUs(pendingSeekPositionUs)
    } else if (lastReadPositionUs != C.TIME_UNSET) {
      currentIndex =
          Util.binarySearchCeil(
              eventTimesUs, lastReadPositionUs, /* inclusive= */ false, /* stayInBounds= */ false)
    }
  }

  /**
   * Seeks to the specified position in microseconds.
   *
   * @param positionUs The seek position in microseconds.
   */
  fun seekToUs(positionUs: Long) {
    currentIndex =
        Util.binarySearchCeil(
            eventTimesUs, positionUs, /* inclusive= */ true, /* stayInBounds= */ false)
    val isPendingSeek = eventStreamAppendable && currentIndex == eventTimesUs.size
    pendingSeekPositionUs = if (isPendingSeek) positionUs else C.TIME_UNSET
  }

  override fun isReady(): Boolean {
    return true
  }

  @Throws(IOException::class)
  override fun maybeThrowError() {
    // Do nothing.
  }

  override fun readData(
      formatHolder: FormatHolder?,
      buffer: DecoderInputBuffer?,
      readFlags: Int
  ): Int {
    val nonNullBuffer = buffer ?: return C.RESULT_NOTHING_READ
    val nonNullFormatHolder = formatHolder ?: return C.RESULT_NOTHING_READ
    val noMoreEventsInStream = currentIndex == eventTimesUs.size
    if (noMoreEventsInStream && !eventStreamAppendable) {
      nonNullBuffer.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
      return C.RESULT_BUFFER_READ
    }
    if ((readFlags and SampleStream.FLAG_REQUIRE_FORMAT) != 0 || !isFormatSentDownstream) {
      nonNullFormatHolder.format = upstreamFormat
      isFormatSentDownstream = true
      return C.RESULT_FORMAT_READ
    }
    if (noMoreEventsInStream) {
      // More events may be appended later.
      return C.RESULT_NOTHING_READ
    }
    val sampleIndex = currentIndex
    if ((readFlags and SampleStream.FLAG_PEEK) == 0) {
      currentIndex++
    }
    if ((readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA) == 0) {
      val serializedEvent = eventMessageEncoder.encode(eventStream.events[sampleIndex])
      nonNullBuffer.ensureSpaceForWrite(serializedEvent.size)
      nonNullBuffer.data!!.put(serializedEvent)
    }
    nonNullBuffer.timeUs = eventTimesUs[sampleIndex]
    nonNullBuffer.setFlags(C.BUFFER_FLAG_KEY_FRAME)
    return C.RESULT_BUFFER_READ
  }

  override fun skipData(positionUs: Long): Int {
    val newIndex = max(currentIndex, Util.binarySearchCeil(eventTimesUs, positionUs, true, false))
    val skipped = newIndex - currentIndex
    currentIndex = newIndex
    return skipped
  }
}
