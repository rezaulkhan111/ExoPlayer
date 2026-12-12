/*
 * Copyright 2020 The Android Open Source Project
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
import com.google.android.exoplayer2.ParserException
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.ParsableBitArray

/** Utility methods for handling AAC audio streams. */
object AacUtil {

  private const val TAG = "AacUtil"

  /** Holds sample format information for AAC audio. */
  class Config internal constructor(
      /** The sample rate in Hertz. */
      @JvmField val sampleRateHz: Int,
      /** The number of channels. */
      @JvmField val channelCount: Int,
      /** The RFC 6381 codecs string. */
      @JvmField val codecs: String
  )

  /** Number of raw audio samples per channel for AAC LC. */
  const val AAC_LC_AUDIO_SAMPLE_COUNT = 1024
  /** Number of raw audio samples per channel for AAC XHE. */
  const val AAC_XHE_AUDIO_SAMPLE_COUNT = AAC_LC_AUDIO_SAMPLE_COUNT
  /** Number of raw audio samples per channel for AAC HE. */
  const val AAC_HE_AUDIO_SAMPLE_COUNT = 2048
  /** Number of raw audio samples per channel for AAC LD. */
  const val AAC_LD_AUDIO_SAMPLE_COUNT = 512

  /** Maximum rate for an AAC LC audio stream, in bytes per second. */
  const val AAC_LC_MAX_RATE_BYTES_PER_SECOND = 800 * 1000 / 8
  /** Maximum rate for an AAC HE V1 audio stream, in bytes per second. */
  const val AAC_HE_V1_MAX_RATE_BYTES_PER_SECOND = 128 * 1000 / 8
  /** Maximum rate for an AAC HE V2 audio stream, in bytes per second. */
  const val AAC_HE_V2_MAX_RATE_BYTES_PER_SECOND = 56 * 1000 / 8
  /** Maximum rate for an AAC XHE audio stream, in bytes per second. */
  const val AAC_XHE_MAX_RATE_BYTES_PER_SECOND = 2048 * 1000 / 8
  /** Maximum rate for an AAC ELD audio stream, in bytes per second. */
  const val AAC_ELD_MAX_RATE_BYTES_PER_SECOND = 64 * 1000 / 8

  private const val AUDIO_SPECIFIC_CONFIG_FREQUENCY_INDEX_ARBITRARY = 0xF
  private val AUDIO_SPECIFIC_CONFIG_SAMPLING_RATE_TABLE = intArrayOf(
      96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350
  )
  private const val AUDIO_SPECIFIC_CONFIG_CHANNEL_CONFIGURATION_INVALID = -1

  private val AUDIO_SPECIFIC_CONFIG_CHANNEL_COUNT_TABLE = intArrayOf(
      0, 1, 2, 3, 4, 5, 6, 8,
      AUDIO_SPECIFIC_CONFIG_CHANNEL_CONFIGURATION_INVALID,
      AUDIO_SPECIFIC_CONFIG_CHANNEL_CONFIGURATION_INVALID,
      AUDIO_SPECIFIC_CONFIG_CHANNEL_CONFIGURATION_INVALID,
      7, 8,
      AUDIO_SPECIFIC_CONFIG_CHANNEL_CONFIGURATION_INVALID,
      8,
      AUDIO_SPECIFIC_CONFIG_CHANNEL_CONFIGURATION_INVALID
  )

  private const val CODECS_STRING_PREFIX = "mp4a.40."

  const val AUDIO_OBJECT_TYPE_AAC_LC = 2
  const val AUDIO_OBJECT_TYPE_AAC_SBR = 5
  const val AUDIO_OBJECT_TYPE_AAC_ER_BSAC = 22
  const val AUDIO_OBJECT_TYPE_AAC_ELD = 23
  const val AUDIO_OBJECT_TYPE_AAC_PS = 29
  private const val AUDIO_OBJECT_TYPE_ESCAPE = 31
  const val AUDIO_OBJECT_TYPE_AAC_XHE = 42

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
      AUDIO_OBJECT_TYPE_AAC_LC,
      AUDIO_OBJECT_TYPE_AAC_SBR,
      AUDIO_OBJECT_TYPE_AAC_ER_BSAC,
      AUDIO_OBJECT_TYPE_AAC_ELD,
      AUDIO_OBJECT_TYPE_AAC_PS,
      AUDIO_OBJECT_TYPE_AAC_XHE
  )
  annotation class AacAudioObjectType

  /**
   * Parses an AAC AudioSpecificConfig, as defined in ISO 14496-3 1.6.2.1
   */
  @JvmStatic
  @Throws(ParserException::class)
  fun parseAudioSpecificConfig(audioSpecificConfig: ByteArray): Config {
    return parseAudioSpecificConfig(
        ParsableBitArray(audioSpecificConfig), /* forceReadToEnd= */ false)
  }

  /**
   * Parses an AAC AudioSpecificConfig, as defined in ISO 14496-3 1.6.2.1
   */
  @JvmStatic
  @Throws(ParserException::class)
  fun parseAudioSpecificConfig(bitArray: ParsableBitArray, forceReadToEnd: Boolean): Config {
    var audioObjectType = getAudioObjectType(bitArray)
    var sampleRateHz = getSamplingFrequency(bitArray)
    var channelConfiguration = bitArray.readBits(4)
    val codecs = CODECS_STRING_PREFIX + audioObjectType
    if (audioObjectType == AUDIO_OBJECT_TYPE_AAC_SBR || audioObjectType == AUDIO_OBJECT_TYPE_AAC_PS) {
      sampleRateHz = getSamplingFrequency(bitArray)
      audioObjectType = getAudioObjectType(bitArray)
      if (audioObjectType == AUDIO_OBJECT_TYPE_AAC_ER_BSAC) {
        channelConfiguration = bitArray.readBits(4)
      }
    }

    if (forceReadToEnd) {
      when (audioObjectType) {
        1, 2, 3, 4, 6, 7, 17, 19, 20, 21, 22, 23 ->
          parseGaSpecificConfig(bitArray, audioObjectType, channelConfiguration)
        else ->
          throw ParserException.createForUnsupportedContainerFeature(
              "Unsupported audio object type: $audioObjectType")
      }
      when (audioObjectType) {
        17, 19, 20, 21, 22, 23 -> {
          val epConfig = bitArray.readBits(2)
          if (epConfig == 2 || epConfig == 3) {
            throw ParserException.createForUnsupportedContainerFeature(
                "Unsupported epConfig: $epConfig")
          }
        }
        else -> {}
      }
    }
    val channelCount = AUDIO_SPECIFIC_CONFIG_CHANNEL_COUNT_TABLE[channelConfiguration]
    if (channelCount == AUDIO_SPECIFIC_CONFIG_CHANNEL_CONFIGURATION_INVALID) {
      throw ParserException.createForMalformedContainer(/* message= */ null, /* cause= */ null)
    }
    return Config(sampleRateHz, channelCount, codecs)
  }

  /**
   * Builds a simple AAC LC AudioSpecificConfig, as defined in ISO 14496-3 1.6.2.1
   */
  @JvmStatic
  fun buildAacLcAudioSpecificConfig(sampleRate: Int, channelCount: Int): ByteArray {
    var sampleRateIndex = C.INDEX_UNSET
    for (i in AUDIO_SPECIFIC_CONFIG_SAMPLING_RATE_TABLE.indices) {
      if (sampleRate == AUDIO_SPECIFIC_CONFIG_SAMPLING_RATE_TABLE[i]) {
        sampleRateIndex = i
      }
    }
    var channelConfig = C.INDEX_UNSET
    for (i in AUDIO_SPECIFIC_CONFIG_CHANNEL_COUNT_TABLE.indices) {
      if (channelCount == AUDIO_SPECIFIC_CONFIG_CHANNEL_COUNT_TABLE[i]) {
        channelConfig = i
      }
    }
    if (sampleRateIndex == C.INDEX_UNSET || channelConfig == C.INDEX_UNSET) {
      throw IllegalArgumentException(
          "Invalid sample rate or number of channels: $sampleRate, $channelCount")
    }
    return buildAudioSpecificConfig(AUDIO_OBJECT_TYPE_AAC_LC, sampleRateIndex, channelConfig)
  }

  /**
   * Builds a simple AudioSpecificConfig, as defined in ISO 14496-3 1.6.2.1
   */
  @JvmStatic
  fun buildAudioSpecificConfig(
      audioObjectType: Int,
      sampleRateIndex: Int,
      channelConfig: Int
  ): ByteArray {
    val specificConfig = ByteArray(2)
    specificConfig[0] = (((audioObjectType shl 3) and 0xF8) or ((sampleRateIndex shr 1) and 0x07)).toByte()
    specificConfig[1] = (((sampleRateIndex shl 7) and 0x80) or ((channelConfig shl 3) and 0x78)).toByte()
    return specificConfig
  }

  private fun getAudioObjectType(bitArray: ParsableBitArray): Int {
    var audioObjectType = bitArray.readBits(5)
    if (audioObjectType == AUDIO_OBJECT_TYPE_ESCAPE) {
      audioObjectType = 32 + bitArray.readBits(6)
    }
    return audioObjectType
  }

  @Throws(ParserException::class)
  private fun getSamplingFrequency(bitArray: ParsableBitArray): Int {
    val samplingFrequency: Int
    val frequencyIndex = bitArray.readBits(4)
    if (frequencyIndex == AUDIO_SPECIFIC_CONFIG_FREQUENCY_INDEX_ARBITRARY) {
      samplingFrequency = bitArray.readBits(24)
    } else if (frequencyIndex < 13) {
      samplingFrequency = AUDIO_SPECIFIC_CONFIG_SAMPLING_RATE_TABLE[frequencyIndex]
    } else {
      throw ParserException.createForMalformedContainer(/* message= */ null, /* cause= */ null)
    }
    return samplingFrequency
  }

  private fun parseGaSpecificConfig(
      bitArray: ParsableBitArray,
      audioObjectType: Int,
      channelConfiguration: Int
  ) {
    val frameLengthFlag = bitArray.readBit()
    if (frameLengthFlag) {
      Log.w(TAG, "Unexpected frameLengthFlag = 1")
    }
    val dependsOnCoreDecoder = bitArray.readBit()
    if (dependsOnCoreDecoder) {
      bitArray.skipBits(14)
    }
    val extensionFlag = bitArray.readBit()
    if (channelConfiguration == 0) {
      throw UnsupportedOperationException()
    }
    if (audioObjectType == 6 || audioObjectType == 20) {
      bitArray.skipBits(3)
    }
    if (extensionFlag) {
      if (audioObjectType == 22) {
        bitArray.skipBits(16)
      }
      if (audioObjectType == 17 ||
          audioObjectType == 19 ||
          audioObjectType == 20 ||
          audioObjectType == 23) {
        bitArray.skipBits(3)
      }
      bitArray.skipBits(1)
    }
  }
}
