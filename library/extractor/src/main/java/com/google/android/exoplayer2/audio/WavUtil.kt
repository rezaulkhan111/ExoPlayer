/*
 * Copyright (C) 2018 The Android Open Source Project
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
package com.google.android.exoplayer2.audio

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.C.PcmEncoding
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.util.Util

/** Utilities for handling WAVE files. */
object WavUtil {

  /** Four character code for "RIFF". */
  const val RIFF_FOURCC = 0x52494646
  /** Four character code for "WAVE". */
  const val WAVE_FOURCC = 0x57415645
  /** Four character code for "fmt ". */
  const val FMT_FOURCC = 0x666d7420
  /** Four character code for "data". */
  const val DATA_FOURCC = 0x64617461
  /** Four character code for "RF64". */
  const val RF64_FOURCC = 0x52463634
  /** Four character code for "ds64". */
  const val DS64_FOURCC = 0x64733634

  /** WAVE type value for integer PCM audio data. */
  const val TYPE_PCM = 0x0001
  /** WAVE type value for float PCM audio data. */
  const val TYPE_FLOAT = 0x0003
  /** WAVE type value for 8-bit ITU-T G.711 A-law audio data. */
  const val TYPE_ALAW = 0x0006
  /** WAVE type value for 8-bit ITU-T G.711 mu-law audio data. */
  const val TYPE_MLAW = 0x0007
  /** WAVE type value for IMA ADPCM audio data. */
  const val TYPE_IMA_ADPCM = 0x0011
  /** WAVE type value for extended WAVE format. */
  const val TYPE_WAVE_FORMAT_EXTENSIBLE = 0xFFFE

  /**
   * Returns the WAVE format type value for the given [C.PcmEncoding].
   *
   * @param pcmEncoding The [C.PcmEncoding] value.
   * @return The corresponding WAVE format type.
   * @throws IllegalArgumentException If `pcmEncoding` is not a [C.PcmEncoding], or if
   *     it's [C.ENCODING_INVALID] or [Format.NO_VALUE].
   */
  @JvmStatic
  fun getTypeForPcmEncoding(@PcmEncoding pcmEncoding: Int): Int {
    return when (pcmEncoding) {
      C.ENCODING_PCM_8BIT,
      C.ENCODING_PCM_16BIT,
      C.ENCODING_PCM_24BIT,
      C.ENCODING_PCM_32BIT -> TYPE_PCM
      C.ENCODING_PCM_FLOAT -> TYPE_FLOAT
      C.ENCODING_PCM_16BIT_BIG_ENDIAN,
      C.ENCODING_INVALID,
      Format.NO_VALUE -> throw IllegalArgumentException()
      else -> throw IllegalArgumentException()
    }
  }

  /**
   * Returns the [C.PcmEncoding] for the given WAVE format type value, or [C.ENCODING_INVALID] if the type is not a known PCM type.
   */
  @JvmStatic
  @PcmEncoding
  fun getPcmEncodingForType(type: Int, bitsPerSample: Int): Int {
    return when (type) {
      TYPE_PCM,
      TYPE_WAVE_FORMAT_EXTENSIBLE -> Util.getPcmEncoding(bitsPerSample)
      TYPE_FLOAT -> if (bitsPerSample == 32) C.ENCODING_PCM_FLOAT else C.ENCODING_INVALID
      else -> C.ENCODING_INVALID
    }
  }
}
