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
package com.google.android.exoplayer2.audio

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.drm.DrmInitData
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.ParsableBitArray
import com.google.android.exoplayer2.util.ParsableByteArray
import java.nio.ByteBuffer

/** Utility methods for parsing AC-4 frames, which are access units in AC-4 bitstreams. */
object Ac4Util {

  /** Holds sample format information as presented by a syncframe header. */
  class SyncFrameInfo internal constructor(
      /** The bitstream version. */
      @JvmField val bitstreamVersion: Int,
      /** The number of audio channels. */
      @JvmField val channelCount: Int,
      /** The audio sampling rate in Hz. */
      @JvmField val sampleRate: Int,
      /** The size of the frame. */
      @JvmField val frameSize: Int,
      /** Number of audio samples in the frame. */
      @JvmField val sampleCount: Int
  )

  const val AC40_SYNCWORD = 0xAC40
  const val AC41_SYNCWORD = 0xAC41

  /** Maximum rate for an AC-4 audio stream, in bytes per second. */
  const val MAX_RATE_BYTES_PER_SECOND = 2688 * 1000 / 8

  private const val CHANNEL_COUNT_2 = 2

  /**
   * The AC-4 sync frame header size for extractor.
   */
  const val SAMPLE_HEADER_SIZE = 7

  /**
   * The header size for AC-4 parser.
   */
  const val HEADER_SIZE_FOR_PARSER = 16

  private val SAMPLE_COUNT = intArrayOf(
      2002, 2000, 1920, 1601, 1600, 1001, 1000, 960, 800, 800, 480, 400, 400, 2048
  )

  /**
   * Returns the AC-4 format given `data` containing the AC4SpecificBox according to ETSI TS 103 190-1 Annex E.
   */
  @JvmStatic
  fun parseAc4AnnexEFormat(
      data: ParsableByteArray,
      trackId: String?,
      language: String?,
      drmInitData: DrmInitData?
  ): Format {
    data.skipBytes(1)
    val sampleRate = if ((data.readUnsignedByte() and 0x20) shr 5 == 1) 48000 else 44100
    return Format.Builder()
        .setId(trackId)
        .setSampleMimeType(MimeTypes.AUDIO_AC4)
        .setChannelCount(CHANNEL_COUNT_2)
        .setSampleRate(sampleRate)
        .setDrmInitData(drmInitData)
        .setLanguage(language)
        .build()
  }

  /**
   * Returns AC-4 format information given `data` containing a syncframe.
   */
  @JvmStatic
  fun parseAc4SyncframeInfo(data: ParsableBitArray): SyncFrameInfo {
    var headerSize = 0
    val syncWord = data.readBits(16)
    headerSize += 2
    var frameSize = data.readBits(16)
    headerSize += 2
    if (frameSize == 0xFFFF) {
      frameSize = data.readBits(24)
      headerSize += 3
    }
    frameSize += headerSize
    if (syncWord == AC41_SYNCWORD) {
      frameSize += 2
    }
    var bitstreamVersion = data.readBits(2)
    if (bitstreamVersion == 3) {
      bitstreamVersion += readVariableBits(data, /* bitsPerRead= */ 2)
    }
    val sequenceCounter = data.readBits(10)
    if (data.readBit()) {
      if (data.readBits(3) > 0) {
        data.skipBits(2)
      }
    }
    val sampleRate = if (data.readBit()) 48000 else 44100
    val frameRateIndex = data.readBits(4)
    var sampleCount = 0
    if (sampleRate == 44100 && frameRateIndex == 13) {
      sampleCount = SAMPLE_COUNT[frameRateIndex]
    } else if (sampleRate == 48000 && frameRateIndex < SAMPLE_COUNT.size) {
      sampleCount = SAMPLE_COUNT[frameRateIndex]
      switchSequence(sequenceCounter % 5, frameRateIndex)?.let { sampleCount += it }
    }
    return SyncFrameInfo(bitstreamVersion, CHANNEL_COUNT_2, sampleRate, frameSize, sampleCount)
  }

  private fun switchSequence(mod: Int, frameRateIndex: Int): Int? {
    return when (mod) {
      1, 3 -> if (frameRateIndex == 3 || frameRateIndex == 8) 1 else null
      2 -> if (frameRateIndex == 8 || frameRateIndex == 11) 1 else null
      4 -> if (frameRateIndex == 3 || frameRateIndex == 8 || frameRateIndex == 11) 1 else null
      else -> null
    }
  }

  /**
   * Returns the size in bytes of the given AC-4 syncframe.
   */
  @JvmStatic
  fun parseAc4SyncframeSize(data: ByteArray, syncword: Int): Int {
    if (data.size < 7) {
      return C.LENGTH_UNSET
    }
    var headerSize = 2
    var frameSize = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
    headerSize += 2
    if (frameSize == 0xFFFF) {
      frameSize = ((data[4].toInt() and 0xFF) shl 16) or ((data[5].toInt() and 0xFF) shl 8) or (data[6].toInt() and 0xFF)
      headerSize += 3
    }
    if (syncword == AC41_SYNCWORD) {
      headerSize += 2
    }
    frameSize += headerSize
    return frameSize
  }

  /**
   * Reads the number of audio samples represented by the given AC-4 syncframe.
   */
  @JvmStatic
  fun parseAc4SyncframeAudioSampleCount(buffer: ByteBuffer): Int {
    val bufferBytes = ByteArray(HEADER_SIZE_FOR_PARSER)
    val position = buffer.position()
    buffer.get(bufferBytes)
    buffer.position(position)
    return parseAc4SyncframeInfo(ParsableBitArray(bufferBytes)).sampleCount
  }

  /** Populates `buffer` with an AC-4 sample header for a sample of the specified size. */
  @JvmStatic
  fun getAc4SampleHeader(size: Int, buffer: ParsableByteArray) {
    buffer.reset(SAMPLE_HEADER_SIZE)
    val data = buffer.data!!
    data[0] = 0xAC.toByte()
    data[1] = 0x40
    data[2] = 0xFF.toByte()
    data[3] = 0xFF.toByte()
    data[4] = ((size shr 16) and 0xFF).toByte()
    data[5] = ((size shr 8) and 0xFF).toByte()
    data[6] = (size and 0xFF).toByte()
  }

  private fun readVariableBits(data: ParsableBitArray, bitsPerRead: Int): Int {
    var value = 0
    while (true) {
      value += data.readBits(bitsPerRead)
      if (!data.readBit()) {
        break
      }
      value++
      value = value shl bitsPerRead
    }
    return value
  }
}
