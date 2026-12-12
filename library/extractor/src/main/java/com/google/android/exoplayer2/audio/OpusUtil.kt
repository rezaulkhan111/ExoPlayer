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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayList

/** Utility methods for handling Opus audio streams. */
object OpusUtil {

  /** Opus streams are always 48000 Hz. */
  const val SAMPLE_RATE = 48_000

  private const val DEFAULT_SEEK_PRE_ROLL_SAMPLES = 3840
  private const val FULL_CODEC_INITIALIZATION_DATA_BUFFER_COUNT = 3

  /**
   * Parses the channel count from an Opus Identification Header.
   *
   * @param header An Opus Identification Header, as defined by RFC 7845.
   * @return The parsed channel count.
   */
  @JvmStatic
  fun getChannelCount(header: ByteArray): Int {
    return header[9].toInt() and 0xFF
  }

  /**
   * Builds codec initialization data from an Opus Identification Header.
   *
   * @param header An Opus Identification Header, as defined by RFC 7845.
   * @return Codec initialization data suitable for an Opus MediaCodec.
   */
  @JvmStatic
  fun buildInitializationData(header: ByteArray): List<ByteArray> {
    val preSkipSamples = getPreSkipSamples(header)
    val preSkipNanos = sampleCountToNanoseconds(preSkipSamples.toLong())
    val seekPreRollNanos = sampleCountToNanoseconds(DEFAULT_SEEK_PRE_ROLL_SAMPLES.toLong())

    val initializationData = ArrayList<ByteArray>(FULL_CODEC_INITIALIZATION_DATA_BUFFER_COUNT)
    initializationData.add(header)
    initializationData.add(buildNativeOrderByteArray(preSkipNanos))
    initializationData.add(buildNativeOrderByteArray(seekPreRollNanos))
    return initializationData
  }

  private fun getPreSkipSamples(header: ByteArray): Int {
    return ((header[11].toInt() and 0xFF) shl 8) or (header[10].toInt() and 0xFF)
  }

  private fun buildNativeOrderByteArray(value: Long): ByteArray {
    return ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(value).array()
  }

  private fun sampleCountToNanoseconds(sampleCount: Long): Long {
    return (sampleCount * C.NANOS_PER_SECOND) / SAMPLE_RATE
  }
}
