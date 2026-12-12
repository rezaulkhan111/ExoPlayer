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
package com.google.android.exoplayer2.text

import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.decoder.DecoderOutputBuffer
import com.google.android.exoplayer2.util.Assertions.checkNotNull

/** Base class for [SubtitleDecoder] output buffers. */
abstract class SubtitleOutputBuffer : DecoderOutputBuffer(), Subtitle {

  private var subtitle: Subtitle? = null
  private var subsampleOffsetUs: Long = 0

  /**
   * Sets the content of the output buffer, consisting of a [Subtitle] and associated metadata.
   */
  fun setContent(timeUs: Long, subtitle: Subtitle, subsampleOffsetUs: Long) {
    this.timeUs = timeUs
    this.subtitle = subtitle
    this.subsampleOffsetUs =
        if (subsampleOffsetUs == Format.OFFSET_SAMPLE_RELATIVE) this.timeUs else subsampleOffsetUs
  }

  override fun getEventTimeCount(): Int {
    return checkNotNull(subtitle)!!.getEventTimeCount()
  }

  override fun getEventTime(index: Int): Long {
    return checkNotNull(subtitle)!!.getEventTime(index) + subsampleOffsetUs
  }

  override fun getNextEventTimeIndex(timeUs: Long): Int {
    return checkNotNull(subtitle)!!.getNextEventTimeIndex(timeUs - subsampleOffsetUs)
  }

  @Suppress("UNCHECKED_CAST")
  override fun getCues(timeUs: Long): List<Cue> {
    return checkNotNull(subtitle)!!.getCues(timeUs - subsampleOffsetUs) as List<Cue>
  }

  override fun clear() {
    super.clear()
    subtitle = null
  }
}
