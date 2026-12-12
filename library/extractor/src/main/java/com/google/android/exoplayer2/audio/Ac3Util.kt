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

import androidx.annotation.IntDef
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.drm.DrmInitData
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.ParsableBitArray
import com.google.android.exoplayer2.util.ParsableByteArray
import com.google.android.exoplayer2.util.Util
import java.nio.ByteBuffer

/**
 * Utility methods for parsing Dolby TrueHD and (E-)AC-3 syncframes. (E-)AC-3 parsing follows the
 * definition in ETSI TS 102 366 V1.4.1.
 */
object Ac3Util {

  /** Holds sample format information as presented by a syncframe header. */
  class SyncFrameInfo internal constructor(
      /**
       * The sample mime type of the bitstream. One of [MimeTypes.AUDIO_AC3] and [MimeTypes.AUDIO_E_AC3].
       */
      @JvmField val mimeType: String?,
      /**
       * The type of the stream if [mimeType] is [MimeTypes.AUDIO_E_AC3], or [STREAM_TYPE_UNDEFINED] otherwise.
       */
      @JvmField @StreamType val streamType: Int,
      /** The number of audio channels. */
      @JvmField val channelCount: Int,
      /** The audio sampling rate in Hz. */
      @JvmField val sampleRate: Int,
      /** The size of the frame. */
      @JvmField val frameSize: Int,
      /** Number of audio samples in the frame. */
      @JvmField val sampleCount: Int
  ) {

    @MustBeDocumented
    @Retention(AnnotationRetention.SOURCE)
    @Target(
        AnnotationTarget.FIELD,
        AnnotationTarget.FUNCTION,
        AnnotationTarget.PROPERTY_GETTER,
        AnnotationTarget.PROPERTY_SETTER,
        AnnotationTarget.VALUE_PARAMETER,
        AnnotationTarget.LOCAL_VARIABLE,
        AnnotationTarget.TYPE
    )
    @IntDef(
        STREAM_TYPE_UNDEFINED,
        STREAM_TYPE_TYPE0,
        STREAM_TYPE_TYPE1,
        STREAM_TYPE_TYPE2
    )
    annotation class StreamType

    companion object {
      const val STREAM_TYPE_UNDEFINED = -1
      const val STREAM_TYPE_TYPE0 = 0
      const val STREAM_TYPE_TYPE1 = 1
      const val STREAM_TYPE_TYPE2 = 2
    }
  }

  /** Maximum rate for an AC-3 audio stream, in bytes per second. */
  const val AC3_MAX_RATE_BYTES_PER_SECOND = 640 * 1000 / 8
  /** Maximum rate for an E-AC-3 audio stream, in bytes per second. */
  const val E_AC3_MAX_RATE_BYTES_PER_SECOND = 6144 * 1000 / 8
  /** Maximum rate for a TrueHD audio stream, in bytes per second. */
  const val TRUEHD_MAX_RATE_BYTES_PER_SECOND = 24500 * 1000 / 8

  /**
   * The number of samples to store in each output chunk when rechunking TrueHD streams.
   */
  const val TRUEHD_RECHUNK_SAMPLE_COUNT = 16
  /**
   * The number of bytes that must be parsed from a TrueHD syncframe to calculate the sample count.
   */
  const val TRUEHD_SYNCFRAME_PREFIX_LENGTH = 10

  private const val AUDIO_SAMPLES_PER_AUDIO_BLOCK = 256
  private const val AC3_SYNCFRAME_AUDIO_SAMPLE_COUNT = 6 * AUDIO_SAMPLES_PER_AUDIO_BLOCK
  private val BLOCKS_PER_SYNCFRAME_BY_NUMBLKSCOD = intArrayOf(1, 2, 3, 6)
  private val SAMPLE_RATE_BY_FSCOD = intArrayOf(48000, 44100, 32000)
  private val SAMPLE_RATE_BY_FSCOD2 = intArrayOf(24000, 22050, 16000)
  private val CHANNEL_COUNT_BY_ACMOD = intArrayOf(2, 1, 2, 3, 3, 4, 4, 5)
  private val BITRATE_BY_HALF_FRMSIZECOD = intArrayOf(
      32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512, 576, 640
  )
  private val SYNCFRAME_SIZE_WORDS_BY_HALF_FRMSIZECOD_44_1 = intArrayOf(
      69, 87, 104, 121, 139, 174, 208, 243, 278, 348, 417, 487, 557, 696, 835, 975, 1114, 1253, 1393
  )

  /**
   * Returns the AC-3 format given `data` containing the AC3SpecificBox according to Annex F.
   */
  @JvmStatic
  fun parseAc3AnnexFFormat(
      data: ParsableByteArray,
      trackId: String?,
      language: String?,
      drmInitData: DrmInitData?
  ): Format {
    val fscod = (data.readUnsignedByte() and 0xC0) shr 6
    val sampleRate = SAMPLE_RATE_BY_FSCOD[fscod]
    val nextByte = data.readUnsignedByte()
    var channelCount = CHANNEL_COUNT_BY_ACMOD[(nextByte and 0x38) shr 3]
    if ((nextByte and 0x04) != 0) {
      channelCount++
    }
    return Format.Builder()
        .setId(trackId)
        .setSampleMimeType(MimeTypes.AUDIO_AC3)
        .setChannelCount(channelCount)
        .setSampleRate(sampleRate)
        .setDrmInitData(drmInitData)
        .setLanguage(language)
        .build()
  }

  /**
   * Returns the E-AC-3 format given `data` containing the EC3SpecificBox according to Annex F.
   */
  @JvmStatic
  fun parseEAc3AnnexFFormat(
      data: ParsableByteArray,
      trackId: String?,
      language: String?,
      drmInitData: DrmInitData?
  ): Format {
    data.skipBytes(2)

    val fscod = (data.readUnsignedByte() and 0xC0) shr 6
    val sampleRate = SAMPLE_RATE_BY_FSCOD[fscod]
    var nextByte = data.readUnsignedByte()
    var channelCount = CHANNEL_COUNT_BY_ACMOD[(nextByte and 0x0E) shr 1]
    if ((nextByte and 0x01) != 0) {
      channelCount++
    }

    nextByte = data.readUnsignedByte()
    val numDepSub = (nextByte and 0x1E) shr 1
    if (numDepSub > 0) {
      val lowByteChanLoc = data.readUnsignedByte()
      if ((lowByteChanLoc and 0x02) != 0) {
        channelCount += 2
      }
    }
    var mimeType = MimeTypes.AUDIO_E_AC3
    if (data.bytesLeft() > 0) {
      nextByte = data.readUnsignedByte()
      if ((nextByte and 0x01) != 0) {
        mimeType = MimeTypes.AUDIO_E_AC3_JOC
      }
    }
    return Format.Builder()
        .setId(trackId)
        .setSampleMimeType(mimeType)
        .setChannelCount(channelCount)
        .setSampleRate(sampleRate)
        .setDrmInitData(drmInitData)
        .setLanguage(language)
        .build()
  }

  /**
   * Returns (E-)AC-3 format information given `data` containing a syncframe.
   */
  @JvmStatic
  fun parseAc3SyncframeInfo(data: ParsableBitArray): SyncFrameInfo {
    val initialPosition = data.position
    data.skipBits(40)
    val isEac3 = data.readBits(5) > 10
    data.position = initialPosition
    var mimeType: String?
    var streamType: Int = SyncFrameInfo.STREAM_TYPE_UNDEFINED
    val sampleRate: Int
    val acmod: Int
    val frameSize: Int
    val sampleCount: Int
    val lfeon: Boolean
    val channelCount: Int
    if (isEac3) {
      data.skipBits(16)
      streamType = when (data.readBits(2)) {
        0 -> SyncFrameInfo.STREAM_TYPE_TYPE0
        1 -> SyncFrameInfo.STREAM_TYPE_TYPE1
        2 -> SyncFrameInfo.STREAM_TYPE_TYPE2
        else -> SyncFrameInfo.STREAM_TYPE_UNDEFINED
      }
      data.skipBits(3)
      frameSize = (data.readBits(11) + 1) * 2
      val fscod = data.readBits(2)
      val audioBlocks: Int
      val numblkscod: Int
      if (fscod == 3) {
        numblkscod = 3
        sampleRate = SAMPLE_RATE_BY_FSCOD2[data.readBits(2)]
        audioBlocks = 6
      } else {
        numblkscod = data.readBits(2)
        audioBlocks = BLOCKS_PER_SYNCFRAME_BY_NUMBLKSCOD[numblkscod]
        sampleRate = SAMPLE_RATE_BY_FSCOD[fscod]
      }
      sampleCount = AUDIO_SAMPLES_PER_AUDIO_BLOCK * audioBlocks
      acmod = data.readBits(3)
      lfeon = data.readBit()
      channelCount = CHANNEL_COUNT_BY_ACMOD[acmod] + (if (lfeon) 1 else 0)
      data.skipBits(5 + 5)
      if (data.readBit()) {
        data.skipBits(8)
      }
      if (acmod == 0) {
        data.skipBits(5)
        if (data.readBit()) {
          data.skipBits(8)
        }
      }
      if (streamType == SyncFrameInfo.STREAM_TYPE_TYPE1 && data.readBit()) {
        data.skipBits(16)
      }
      if (data.readBit()) {
        if (acmod > 2) {
          data.skipBits(2)
        }
        if ((acmod and 0x01) != 0 && acmod > 2) {
          data.skipBits(3 + 3)
        }
        if ((acmod and 0x04) != 0) {
          data.skipBits(6)
        }
        if (lfeon && data.readBit()) {
          data.skipBits(5)
        }
        if (streamType == SyncFrameInfo.STREAM_TYPE_TYPE0) {
          if (data.readBit()) {
            data.skipBits(6)
          }
          if (acmod == 0 && data.readBit()) {
            data.skipBits(6)
          }
          if (data.readBit()) {
            data.skipBits(6)
          }
          val mixdef = data.readBits(2)
          if (mixdef == 1) {
            data.skipBits(1 + 1 + 3)
          } else if (mixdef == 2) {
            data.skipBits(12)
          } else if (mixdef == 3) {
            val mixdeflen = data.readBits(5)
            if (data.readBit()) {
              data.skipBits(1 + 1 + 3)
              if (data.readBit()) {
                data.skipBits(4)
              }
              if (data.readBit()) {
                data.skipBits(4)
              }
              if (data.readBit()) {
                data.skipBits(4)
              }
              if (data.readBit()) {
                data.skipBits(4)
              }
              if (data.readBit()) {
                data.skipBits(4)
              }
              if (data.readBit()) {
                data.skipBits(4)
              }
              if (data.readBit()) {
                data.skipBits(4)
              }
              if (data.readBit()) {
                if (data.readBit()) {
                  data.skipBits(4)
                }
                if (data.readBit()) {
                  data.skipBits(4)
                }
              }
            }
            if (data.readBit()) {
              data.skipBits(5)
              if (data.readBit()) {
                data.skipBits(5 + 2)
                if (data.readBit()) {
                  data.skipBits(5 + 3)
                }
              }
            }
            data.skipBits(8 * (mixdeflen + 2))
            data.byteAlign()
          }
          if (acmod < 2) {
            if (data.readBit()) {
              data.skipBits(8 + 6)
            }
            if (acmod == 0) {
              if (data.readBit()) {
                data.skipBits(8 + 6)
              }
            }
          }
          if (data.readBit()) {
            if (numblkscod == 0) {
              data.skipBits(5)
            } else {
              for (blk in 0 until audioBlocks) {
                if (data.readBit()) {
                  data.skipBits(5)
                }
              }
            }
          }
        }
      }
      if (data.readBit()) {
        data.skipBits(3 + 1 + 1)
        if (acmod == 2) {
          data.skipBits(2 + 2)
        }
        if (acmod >= 6) {
          data.skipBits(2)
        }
        if (data.readBit()) {
          data.skipBits(5 + 2 + 1)
        }
        if (acmod == 0 && data.readBit()) {
          data.skipBits(5 + 2 + 1)
        }
        if (fscod < 3) {
          data.skipBit()
        }
      }
      if (streamType == SyncFrameInfo.STREAM_TYPE_TYPE0 && numblkscod != 3) {
        data.skipBit()
      }
      if (streamType == SyncFrameInfo.STREAM_TYPE_TYPE2 && (numblkscod == 3 || data.readBit())) {
        data.skipBits(6)
      }
      mimeType = MimeTypes.AUDIO_E_AC3
      if (data.readBit()) {
        val addbsil = data.readBits(6)
        if (addbsil == 1 && data.readBits(8) == 1) {
          mimeType = MimeTypes.AUDIO_E_AC3_JOC
        }
      }
    } else {
      mimeType = MimeTypes.AUDIO_AC3
      data.skipBits(16 + 16)
      val fscod = data.readBits(2)
      if (fscod == 3) {
        mimeType = null
      }
      val frmsizecod = data.readBits(6)
      frameSize = getAc3SyncframeSize(fscod, frmsizecod)
      data.skipBits(5 + 3)
      acmod = data.readBits(3)
      if ((acmod and 0x01) != 0 && acmod != 1) {
        data.skipBits(2)
      }
      if ((acmod and 0x04) != 0) {
        data.skipBits(2)
      }
      if (acmod == 2) {
        data.skipBits(2)
      }
      sampleRate = if (fscod < SAMPLE_RATE_BY_FSCOD.size) SAMPLE_RATE_BY_FSCOD[fscod] else Format.NO_VALUE
      sampleCount = AC3_SYNCFRAME_AUDIO_SAMPLE_COUNT
      lfeon = data.readBit()
      channelCount = CHANNEL_COUNT_BY_ACMOD[acmod] + (if (lfeon) 1 else 0)
    }
    return SyncFrameInfo(mimeType, streamType, channelCount, sampleRate, frameSize, sampleCount)
  }

  /**
   * Returns the size in bytes of the given (E-)AC-3 syncframe.
   */
  @JvmStatic
  fun parseAc3SyncframeSize(data: ByteArray): Int {
    if (data.size < 6) {
      return C.LENGTH_UNSET
    }
    val isEac3 = ((data[5].toInt() and 0xF8) shr 3) > 10
    return if (isEac3) {
      var frmsiz = (data[2].toInt() and 0x07) shl 8
      frmsiz = frmsiz or (data[3].toInt() and 0xFF)
      (frmsiz + 1) * 2
    } else {
      val fscod = (data[4].toInt() and 0xC0) shr 6
      val frmsizecod = data[4].toInt() and 0x3F
      getAc3SyncframeSize(fscod, frmsizecod)
    }
  }

  /**
   * Reads the number of audio samples represented by the given (E-)AC-3 syncframe.
   */
  @JvmStatic
  fun parseAc3SyncframeAudioSampleCount(buffer: ByteBuffer): Int {
    val isEac3 = ((buffer.get(buffer.position() + 5).toInt() and 0xF8) shr 3) > 10
    return if (isEac3) {
      val fscod = (buffer.get(buffer.position() + 4).toInt() and 0xC0) shr 6
      val numblkscod = if (fscod == 0x03) 3 else (buffer.get(buffer.position() + 4).toInt() and 0x30) shr 4
      BLOCKS_PER_SYNCFRAME_BY_NUMBLKSCOD[numblkscod] * AUDIO_SAMPLES_PER_AUDIO_BLOCK
    } else {
      AC3_SYNCFRAME_AUDIO_SAMPLE_COUNT
    }
  }

  /**
   * Returns the offset relative to the buffer's position of the start of a TrueHD syncframe.
   */
  @JvmStatic
  fun findTrueHdSyncframeOffset(buffer: ByteBuffer): Int {
    val startIndex = buffer.position()
    val endIndex = buffer.limit() - TRUEHD_SYNCFRAME_PREFIX_LENGTH
    for (i in startIndex..endIndex) {
      if ((Util.getBigEndianInt(buffer, i + 4) and -0x2) == -0x78d9046) {
        return i - startIndex
      }
    }
    return C.INDEX_UNSET
  }

  /**
   * Returns the number of audio samples represented by the given TrueHD syncframe.
   */
  @JvmStatic
  fun parseTrueHdSyncframeAudioSampleCount(syncframe: ByteArray): Int {
    if (syncframe[4] != 0xF8.toByte() ||
        syncframe[5] != 0x72.toByte() ||
        syncframe[6] != 0x6F.toByte() ||
        (syncframe[7].toInt() and 0xFE) != 0xBA) {
      return 0
    }
    val isMlp = (syncframe[7].toInt() and 0xFF) == 0xBB
    return 40 shl ((syncframe[if (isMlp) 9 else 8].toInt() shr 4) and 0x07)
  }

  /**
   * Reads the number of audio samples represented by a TrueHD syncframe.
   */
  @JvmStatic
  fun parseTrueHdSyncframeAudioSampleCount(buffer: ByteBuffer, offset: Int): Int {
    val isMlp = (buffer.get(buffer.position() + offset + 7).toInt() and 0xFF) == 0xBB
    return 40 shl ((buffer.get(buffer.position() + offset + (if (isMlp) 9 else 8)).toInt() shr 4) and 0x07)
  }

  private fun getAc3SyncframeSize(fscod: Int, frmsizecod: Int): Int {
    val halfFrmsizecod = frmsizecod / 2
    if (fscod < 0 ||
        fscod >= SAMPLE_RATE_BY_FSCOD.size ||
        frmsizecod < 0 ||
        halfFrmsizecod >= SYNCFRAME_SIZE_WORDS_BY_HALF_FRMSIZECOD_44_1.size) {
      return C.LENGTH_UNSET
    }
    val sampleRate = SAMPLE_RATE_BY_FSCOD[fscod]
    if (sampleRate == 44100) {
      return 2 * (SYNCFRAME_SIZE_WORDS_BY_HALF_FRMSIZECOD_44_1[halfFrmsizecod] + (frmsizecod % 2))
    }
    val bitrate = BITRATE_BY_HALF_FRMSIZECOD[halfFrmsizecod]
    return if (sampleRate == 32000) {
      6 * bitrate
    } else {
      4 * bitrate
    }
  }
}
