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
package com.google.android.exoplayer2.audio

import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.drm.DrmInitData
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.ParsableBitArray
import java.nio.ByteBuffer
import java.util.Arrays

/** Utility methods for parsing DTS frames. */
object DtsUtil {

  /** Maximum rate for a DTS audio stream, in bytes per second. */
  const val DTS_MAX_RATE_BYTES_PER_SECOND = 1536 * 1000 / 8
  /** Maximum rate for a DTS-HD audio stream, in bytes per second. */
  const val DTS_HD_MAX_RATE_BYTES_PER_SECOND = 18000 * 1000 / 8

  private const val SYNC_VALUE_BE = 0x7FFE8001
  private const val SYNC_VALUE_14B_BE = 0x1FFFE800
  private const val SYNC_VALUE_LE = -0x180FDF8
  private const val SYNC_VALUE_14B_LE = -0xE0FF18

  private val FIRST_BYTE_BE = (SYNC_VALUE_BE ushr 24).toByte()
  private val FIRST_BYTE_14B_BE = (SYNC_VALUE_14B_BE ushr 24).toByte()
  private val FIRST_BYTE_LE = (SYNC_VALUE_LE ushr 24).toByte()
  private val FIRST_BYTE_14B_LE = (SYNC_VALUE_14B_LE ushr 24).toByte()

  private val CHANNELS_BY_AMODE = intArrayOf(1, 2, 2, 2, 2, 3, 3, 4, 4, 5, 6, 6, 6, 7, 8, 8)
  private val SAMPLE_RATE_BY_SFREQ = intArrayOf(
      -1, 8000, 16000, 32000, -1, -1, 11025, 22050, 44100, -1, -1, 12000, 24000, 48000, -1, -1
  )
  private val TWICE_BITRATE_KBPS_BY_RATE = intArrayOf(
      64, 112, 128, 192, 224, 256, 384, 448, 512, 640, 768, 896, 1024, 1152, 1280, 1536, 1920,
      2048, 2304, 2560, 2688, 2816, 2823, 2944, 3072, 3840, 4096, 6144, 7680
  )

  /**
   * Returns whether a given integer matches a DTS sync word.
   */
  @JvmStatic
  fun isSyncWord(word: Int): Boolean {
    return word == SYNC_VALUE_BE ||
        word == SYNC_VALUE_LE ||
        word == SYNC_VALUE_14B_BE ||
        word == SYNC_VALUE_14B_LE
  }

  /**
   * Returns the DTS format given `frame` containing the DTS frame.
   */
  @JvmStatic
  fun parseDtsFormat(
      frame: ByteArray,
      trackId: String?,
      language: String?,
      drmInitData: DrmInitData?
  ): Format {
    val frameBits = getNormalizedFrameHeader(frame)
    frameBits.skipBits(32 + 1 + 5 + 1 + 7 + 14)
    val amode = frameBits.readBits(6)
    var channelCount = CHANNELS_BY_AMODE[amode]
    val sfreq = frameBits.readBits(4)
    val sampleRate = SAMPLE_RATE_BY_SFREQ[sfreq]
    val rate = frameBits.readBits(5)
    val bitrate =
        if (rate >= TWICE_BITRATE_KBPS_BY_RATE.size)
          Format.NO_VALUE
        else TWICE_BITRATE_KBPS_BY_RATE[rate] * 1000 / 2
    frameBits.skipBits(10)
    channelCount += if (frameBits.readBits(2) > 0) 1 else 0
    return Format.Builder()
        .setId(trackId)
        .setSampleMimeType(MimeTypes.AUDIO_DTS)
        .setAverageBitrate(bitrate)
        .setChannelCount(channelCount)
        .setSampleRate(sampleRate)
        .setDrmInitData(drmInitData)
        .setLanguage(language)
        .build()
  }

  /**
   * Returns the number of audio samples represented by the given DTS frame.
   */
  @JvmStatic
  fun parseDtsAudioSampleCount(data: ByteArray): Int {
    val nblks = when (data[0]) {
      FIRST_BYTE_LE -> ((data[5].toInt() and 0x01) shl 6) or ((data[4].toInt() and 0xFC) shr 2)
      FIRST_BYTE_14B_LE -> ((data[4].toInt() and 0x07) shl 4) or ((data[7].toInt() and 0x3C) shr 2)
      FIRST_BYTE_14B_BE -> ((data[5].toInt() and 0x07) shl 4) or ((data[6].toInt() and 0x3C) shr 2)
      else -> ((data[4].toInt() and 0x01) shl 6) or ((data[5].toInt() and 0xFC) shr 2)
    }
    return (nblks + 1) * 32
  }

  /**
   * Reads the number of audio samples represented by the given DTS frame in a [ByteBuffer].
   */
  @JvmStatic
  fun parseDtsAudioSampleCount(buffer: ByteBuffer): Int {
    val position = buffer.position()
    val nblks = when (buffer.get(position)) {
      FIRST_BYTE_LE -> ((buffer.get(position + 5).toInt() and 0x01) shl 6) or ((buffer.get(position + 4).toInt() and 0xFC) shr 2)
      FIRST_BYTE_14B_LE -> ((buffer.get(position + 4).toInt() and 0x07) shl 4) or ((buffer.get(position + 7).toInt() and 0x3C) shr 2)
      FIRST_BYTE_14B_BE -> ((buffer.get(position + 5).toInt() and 0x07) shl 4) or ((buffer.get(position + 6).toInt() and 0x3C) shr 2)
      else -> ((buffer.get(position + 4).toInt() and 0x01) shl 6) or ((buffer.get(position + 5).toInt() and 0xFC) shr 2)
    }
    return (nblks + 1) * 32
  }

  /**
   * Returns the size in bytes of the given DTS frame.
   */
  @JvmStatic
  fun getDtsFrameSize(data: ByteArray): Int {
    var fsize: Int
    var uses14BitPerWord = false
    when (data[0]) {
      FIRST_BYTE_14B_BE -> {
        fsize = (((data[6].toInt() and 0x03) shl 12) or ((data[7].toInt() and 0xFF) shl 4) or ((data[8].toInt() and 0x3C) shr 2)) + 1
        uses14BitPerWord = true
      }
      FIRST_BYTE_LE -> {
        fsize = (((data[4].toInt() and 0x03) shl 12) or ((data[7].toInt() and 0xFF) shl 4) or ((data[6].toInt() and 0xF0) shr 4)) + 1
      }
      FIRST_BYTE_14B_LE -> {
        fsize = (((data[7].toInt() and 0x03) shl 12) or ((data[6].toInt() and 0xFF) shl 4) or ((data[9].toInt() and 0x3C) shr 2)) + 1
        uses14BitPerWord = true
      }
      else -> {
        fsize = (((data[5].toInt() and 0x03) shl 12) or ((data[6].toInt() and 0xFF) shl 4) or ((data[7].toInt() and 0xF0) shr 4)) + 1
      }
    }
    return if (uses14BitPerWord) fsize * 16 / 14 else fsize
  }

  private fun getNormalizedFrameHeader(frameHeader: ByteArray): ParsableBitArray {
    var header = frameHeader
    if (header[0] == FIRST_BYTE_BE) {
      return ParsableBitArray(header)
    }
    header = Arrays.copyOf(header, header.size)
    if (isLittleEndianFrameHeader(header)) {
      for (i in 0 until header.size - 1 step 2) {
        val temp = header[i]
        header[i] = header[i + 1]
        header[i + 1] = temp
      }
    }
    val frameBits = ParsableBitArray(header)
    if (header[0] == (SYNC_VALUE_14B_BE shr 24).toByte()) {
      val scratchBits = ParsableBitArray(header)
      while (scratchBits.bitsLeft() >= 16) {
        scratchBits.skipBits(2)
        frameBits.putInt(scratchBits.readBits(14), 14)
      }
    }
    frameBits.reset(header)
    return frameBits
  }

  private fun isLittleEndianFrameHeader(frameHeader: ByteArray): Boolean {
    return frameHeader[0] == FIRST_BYTE_LE || frameHeader[0] == FIRST_BYTE_14B_LE
  }
}
