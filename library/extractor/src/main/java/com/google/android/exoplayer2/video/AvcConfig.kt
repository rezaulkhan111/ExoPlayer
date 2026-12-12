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
package com.google.android.exoplayer2.video

import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.ParserException
import com.google.android.exoplayer2.util.CodecSpecificDataUtil
import com.google.android.exoplayer2.util.NalUnitUtil
import com.google.android.exoplayer2.util.ParsableByteArray
import java.util.ArrayList

/** AVC configuration data. */
class AvcConfig private constructor(
    /**
     * List of buffers containing the codec-specific data to be provided to the decoder.
     */
    @JvmField val initializationData: List<ByteArray>,
    /** The length of the NAL unit length field in the bitstream's container, in bytes. */
    @JvmField val nalUnitLengthFieldLength: Int,
    /** The width of each decoded frame, or [Format.NO_VALUE] if unknown. */
    @JvmField val width: Int,
    /** The height of each decoded frame, or [Format.NO_VALUE] if unknown. */
    @JvmField val height: Int,
    /** The pixel width to height ratio. */
    @JvmField val pixelWidthHeightRatio: Float,
    /**
     * An RFC 6381 codecs string representing the video format, or `null` if not known.
     */
    @JvmField val codecs: String?
) {

  companion object {

    /**
     * Parses AVC configuration data.
     *
     * @param data A [ParsableByteArray], whose position is set to the start of the AVC configuration data to parse.
     * @return A parsed representation of the AVC configuration data.
     * @throws ParserException If an error occurred parsing the data.
     */
    @JvmStatic
    @Throws(ParserException::class)
    fun parse(data: ParsableByteArray): AvcConfig {
      try {
        data.skipBytes(4)
        val nalUnitLengthFieldLength = (data.readUnsignedByte() and 0x3) + 1
        if (nalUnitLengthFieldLength == 3) {
          throw IllegalStateException()
        }
        val initializationData = ArrayList<ByteArray>()
        val numSequenceParameterSets = data.readUnsignedByte() and 0x1F
        for (j in 0 until numSequenceParameterSets) {
          initializationData.add(buildNalUnitForChild(data))
        }
        val numPictureParameterSets = data.readUnsignedByte()
        for (j in 0 until numPictureParameterSets) {
          initializationData.add(buildNalUnitForChild(data))
        }

        var width = Format.NO_VALUE
        var height = Format.NO_VALUE
        var pixelWidthHeightRatio = 1f
        var codecs: String? = null
        if (numSequenceParameterSets > 0) {
          val sps = initializationData[0]
          val spsData =
              NalUnitUtil.parseSpsNalUnit(
                  initializationData[0], nalUnitLengthFieldLength, sps.size)
          width = spsData.width
          height = spsData.height
          pixelWidthHeightRatio = spsData.pixelWidthHeightRatio
          codecs =
              CodecSpecificDataUtil.buildAvcCodecString(
                  spsData.profileIdc, spsData.constraintsFlagsAndReservedZero2Bits, spsData.levelIdc)
        }

        return AvcConfig(
            initializationData,
            nalUnitLengthFieldLength,
            width,
            height,
            pixelWidthHeightRatio,
            codecs)
      } catch (e: ArrayIndexOutOfBoundsException) {
        throw ParserException.createForMalformedContainer("Error parsing AVC config", e)
      }
    }

    private fun buildNalUnitForChild(data: ParsableByteArray): ByteArray {
      val length = data.readUnsignedShort()
      val offset = data.getPosition()
      data.skipBytes(length)
      return CodecSpecificDataUtil.buildNalUnit(data.data, offset, length)
    }
  }
}
