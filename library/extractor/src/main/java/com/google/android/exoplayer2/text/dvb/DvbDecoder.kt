/*
 * Copyright (C) 2017 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.android.exoplayer2.text.dvb

import com.google.android.exoplayer2.text.SimpleSubtitleDecoder
import com.google.android.exoplayer2.text.Subtitle
import com.google.android.exoplayer2.util.ParsableByteArray

/** A [SimpleSubtitleDecoder] for DVB subtitles. */
class DvbDecoder(initializationData: List<ByteArray>) : SimpleSubtitleDecoder("DvbDecoder") {

  private val parser: DvbParser

  init {
    val data = ParsableByteArray(initializationData[0])
    val subtitleCompositionPage = data.readUnsignedShort()
    val subtitleAncillaryPage = data.readUnsignedShort()
    parser = DvbParser(subtitleCompositionPage, subtitleAncillaryPage)
  }

  override fun decode(data: ByteArray, length: Int, reset: Boolean): Subtitle {
    if (reset) {
      parser.reset()
    }
    return DvbSubtitle(parser.decode(data, length))
  }
}
