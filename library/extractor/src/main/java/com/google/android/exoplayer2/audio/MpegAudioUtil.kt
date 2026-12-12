/*
 * Copyright (C) 2020 The Android Open Source Project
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
import com.google.android.exoplayer2.util.MimeTypes

/** Utility methods for handling MPEG audio streams. */
object MpegAudioUtil {

  /** Stores the metadata for an MPEG audio frame. */
  class Header {

    /** MPEG audio header version. */
    @JvmField var version: Int = 0

    /** The mime type. */
    @JvmField var mimeType: String? = null

    /** Size of the frame associated with this header, in bytes. */
    @JvmField var frameSize: Int = 0

    /** Sample rate in samples per second. */
    @JvmField var sampleRate: Int = 0

    /** Number of audio channels in the frame. */
    @JvmField var channels: Int = 0

    /** Bitrate of the frame in bit/s. */
    @JvmField var bitrate: Int = 0

    /** Number of samples stored in the frame. */
    @JvmField var samplesPerFrame: Int = 0

    /**
     * Populates the fields in this instance to reflect the MPEG audio header in `headerData`,
     * returning whether the header was valid.
     */
    fun setForHeaderData(headerData: Int): Boolean {
      if (!isMagicPresent(headerData)) {
        return false
      }

      val version = (headerData ushr 19) and 3
      if (version == 1) {
        return false
      }

      val layer = (headerData ushr 17) and 3
      if (layer == 0) {
        return false
      }

      val bitrateIndex = (headerData ushr 12) and 15
      if (bitrateIndex == 0 || bitrateIndex == 0xF) {
        return false
      }

      val samplingRateIndex = (headerData ushr 10) and 3
      if (samplingRateIndex == 3) {
        return false
      }

      this.version = version
      mimeType = MIME_TYPE_BY_LAYER[3 - layer]
      sampleRate = SAMPLING_RATE_V1[samplingRateIndex]
      if (version == 2) {
        sampleRate /= 2
      } else if (version == 0) {
        sampleRate /= 4
      }
      val padding = (headerData ushr 9) and 1
      samplesPerFrame = getFrameSizeInSamples(version, layer)
      if (layer == 3) {
        bitrate = if (version == 3) BITRATE_V1_L1[bitrateIndex - 1] else BITRATE_V2_L1[bitrateIndex - 1]
        frameSize = (12 * bitrate / sampleRate + padding) * 4
      } else {
        if (version == 3) {
          bitrate = if (layer == 2) BITRATE_V1_L2[bitrateIndex - 1] else BITRATE_V1_L3[bitrateIndex - 1]
          frameSize = 144 * bitrate / sampleRate + padding
        } else {
          bitrate = BITRATE_V2[bitrateIndex - 1]
          frameSize = (if (layer == 1) 72 else 144) * bitrate / sampleRate + padding
        }
      }
      channels = if (((headerData shr 6) and 3) == 3) 1 else 2
      return true
    }
  }

  /**
   * Returns the size of the frame associated with `header`, or [C.LENGTH_UNSET] if it is invalid.
   */
  @JvmStatic
  fun getFrameSize(headerData: Int): Int {
    if (!isMagicPresent(headerData)) {
      return C.LENGTH_UNSET
    }

    val version = (headerData ushr 19) and 3
    if (version == 1) {
      return C.LENGTH_UNSET
    }

    val layer = (headerData ushr 17) and 3
    if (layer == 0) {
      return C.LENGTH_UNSET
    }

    val bitrateIndex = (headerData ushr 12) and 15
    if (bitrateIndex == 0 || bitrateIndex == 0xF) {
      return C.LENGTH_UNSET
    }

    val samplingRateIndex = (headerData ushr 10) and 3
    if (samplingRateIndex == 3) {
      return C.LENGTH_UNSET
    }

    var samplingRate = SAMPLING_RATE_V1[samplingRateIndex]
    if (version == 2) {
      samplingRate /= 2
    } else if (version == 0) {
      samplingRate /= 4
    }

    val bitrate: Int
    val padding = (headerData ushr 9) and 1
    if (layer == 3) {
      bitrate = if (version == 3) BITRATE_V1_L1[bitrateIndex - 1] else BITRATE_V2_L1[bitrateIndex - 1]
      return (12 * bitrate / samplingRate + padding) * 4
    } else {
      bitrate = if (version == 3) {
        if (layer == 2) BITRATE_V1_L2[bitrateIndex - 1] else BITRATE_V1_L3[bitrateIndex - 1]
      } else {
        BITRATE_V2[bitrateIndex - 1]
      }
    }

    return if (version == 3) {
      144 * bitrate / samplingRate + padding
    } else {
      (if (layer == 1) 72 else 144) * bitrate / samplingRate + padding
    }
  }

  /**
   * Returns the number of samples per frame associated with `headerData`, or [C.LENGTH_UNSET] if it is invalid.
   */
  @JvmStatic
  fun parseMpegAudioFrameSampleCount(headerData: Int): Int {
    if (!isMagicPresent(headerData)) {
      return C.LENGTH_UNSET
    }

    val version = (headerData ushr 19) and 3
    if (version == 1) {
      return C.LENGTH_UNSET
    }

    val layer = (headerData ushr 17) and 3
    if (layer == 0) {
      return C.LENGTH_UNSET
    }

    val bitrateIndex = (headerData ushr 12) and 15
    val samplingRateIndex = (headerData ushr 10) and 3
    if (bitrateIndex == 0 || bitrateIndex == 0xF || samplingRateIndex == 3) {
      return C.LENGTH_UNSET
    }

    return getFrameSizeInSamples(version, layer)
  }

  /** Theoretical maximum frame size for an MPEG audio stream. */
  const val MAX_FRAME_SIZE_BYTES = 4096

  /** Maximum rate for an MPEG audio stream corresponding to MPEG-1 layer III, in bytes per second. */
  const val MAX_RATE_BYTES_PER_SECOND = 320 * 1000 / 8

  private val MIME_TYPE_BY_LAYER = arrayOf(
      MimeTypes.AUDIO_MPEG_L1, MimeTypes.AUDIO_MPEG_L2, MimeTypes.AUDIO_MPEG
  )
  private val SAMPLING_RATE_V1 = intArrayOf(44100, 48000, 32000)
  private val BITRATE_V1_L1 = intArrayOf(
      32000, 64000, 96000, 128000, 160000, 192000, 224000, 256000, 288000, 320000, 352000, 384000,
      416000, 448000
  )
  private val BITRATE_V2_L1 = intArrayOf(
      32000, 48000, 56000, 64000, 80000, 96000, 112000, 128000, 144000, 160000, 176000, 192000,
      224000, 256000
  )
  private val BITRATE_V1_L2 = intArrayOf(
      32000, 48000, 56000, 64000, 80000, 96000, 112000, 128000, 160000, 192000, 224000, 256000,
      320000, 384000
  )
  private val BITRATE_V1_L3 = intArrayOf(
      32000, 40000, 48000, 56000, 64000, 80000, 96000, 112000, 128000, 160000, 192000, 224000, 256000,
      320000
  )
  private val BITRATE_V2 = intArrayOf(
      8000, 16000, 24000, 32000, 40000, 48000, 56000, 64000, 80000, 96000, 112000, 128000, 144000,
      160000
  )

  private const val SAMPLES_PER_FRAME_L1 = 384
  private const val SAMPLES_PER_FRAME_L2 = 1152
  private const val SAMPLES_PER_FRAME_L3_V1 = 1152
  private const val SAMPLES_PER_FRAME_L3_V2 = 576

  private fun isMagicPresent(headerData: Int): Boolean {
    return (headerData and -0x200000) == -0x200000
  }

  private fun getFrameSizeInSamples(version: Int, layer: Int): Int {
    return when (layer) {
      1 -> if (version == 3) SAMPLES_PER_FRAME_L3_V1 else SAMPLES_PER_FRAME_L3_V2
      2 -> SAMPLES_PER_FRAME_L2
      3 -> SAMPLES_PER_FRAME_L1
      else -> throw IllegalArgumentException()
    }
  }
}
