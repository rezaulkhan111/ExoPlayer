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

/** HEVC configuration data. */
class HevcConfig private constructor(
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

    private const val SPS_NAL_UNIT_TYPE = 33

    /**
     * Parses HEVC configuration data.
     *
     * @param data A [ParsableByteArray], whose position is set to the start of the HEVC configuration data to parse.
     * @return A parsed representation of the HEVC configuration data.
     * @throws ParserException If an error occurred parsing the data.
     */
    @JvmStatic
    @Throws(ParserException::class)
    fun parse(data: ParsableByteArray): HevcConfig {
      try {
        data.skipBytes(21)
        val lengthSizeMinusOne = data.readUnsignedByte() and 0x03

        val numberOfArrays = data.readUnsignedByte()
        var csdLength = 0
        val csdStartPosition = data.getPosition()
        for (i in 0 until numberOfArrays) {
          data.skipBytes(1)
          val numberOfNalUnits = data.readUnsignedShort()
          for (j in 0 until numberOfNalUnits) {
            val nalUnitLength = data.readUnsignedShort()
            csdLength += 4 + nalUnitLength
            data.skipBytes(nalUnitLength)
          }
        }

        data.setPosition(csdStartPosition)
        val buffer = ByteArray(csdLength)
        var bufferPosition = 0
        var width = Format.NO_VALUE
        var height = Format.NO_VALUE
        var pixelWidthHeightRatio = 1f
        var codecs: String? = null
        for (i in 0 until numberOfArrays) {
          val nalUnitType = data.readUnsignedByte() and 0x3F
          val numberOfNalUnits = data.readUnsignedShort()
          for (j in 0 until numberOfNalUnits) {
            val nalUnitLength = data.readUnsignedShort()
            System.arraycopy(
                NalUnitUtil.NAL_START_CODE,
                0,
                buffer,
                bufferPosition,
                NalUnitUtil.NAL_START_CODE.size)
            bufferPosition += NalUnitUtil.NAL_START_CODE.size
            System.arraycopy(
                data.data!!, data.getPosition(), buffer, bufferPosition, nalUnitLength)
            if (nalUnitType == SPS_NAL_UNIT_TYPE && j == 0) {
              val spsData =
                  NalUnitUtil.parseH265SpsNalUnit(
                      buffer, bufferPosition, bufferPosition + nalUnitLength)
              width = spsData.width
              height = spsData.height
              pixelWidthHeightRatio = spsData.pixelWidthHeightRatio
              codecs =
                  CodecSpecificDataUtil.buildHevcCodecString(
                      spsData.generalProfileSpace,
                      spsData.generalTierFlag,
                      spsData.generalProfileIdc,
                      spsData.generalProfileCompatibilityFlags,
                      spsData.constraintBytes,
                      spsData.generalLevelIdc)
            }
            bufferPosition += nalUnitLength
            data.skipBytes(nalUnitLength)
          }
        }

        val initializationData =
            if (csdLength == 0) emptyList() else listOf(buffer)
        return HevcConfig(
            initializationData, lengthSizeMinusOne + 1, width, height, pixelWidthHeightRatio, codecs)
      } catch (e: ArrayIndexOutOfBoundsException) {
        throw ParserException.createForMalformedContainer("Error parsing HEVC config", e)
      }
    }
  }
}
