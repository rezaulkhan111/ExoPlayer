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
package com.google.android.exoplayer2.util

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions.checkState
import java.nio.ByteBuffer
import kotlin.math.min

/** Utility methods for handling H.264/AVC and H.265/HEVC NAL units. */
object NalUnitUtil {

  private const val TAG = "NalUnitUtil"

  /** Coded slice of a non-IDR picture. */
  const val NAL_UNIT_TYPE_NON_IDR = 1
  /** Coded slice data partition A. */
  const val NAL_UNIT_TYPE_PARTITION_A = 2
  /** Coded slice of an IDR picture. */
  const val NAL_UNIT_TYPE_IDR = 5
  /** Supplemental enhancement information. */
  const val NAL_UNIT_TYPE_SEI = 6
  /** Sequence parameter set. */
  const val NAL_UNIT_TYPE_SPS = 7
  /** Picture parameter set. */
  const val NAL_UNIT_TYPE_PPS = 8
  /** Access unit delimiter. */
  const val NAL_UNIT_TYPE_AUD = 9

  /** Holds data parsed from a H.264 sequence parameter set NAL unit. */
  class SpsData(
      @JvmField val profileIdc: Int,
      @JvmField val constraintsFlagsAndReservedZero2Bits: Int,
      @JvmField val levelIdc: Int,
      @JvmField val seqParameterSetId: Int,
      @JvmField val maxNumRefFrames: Int,
      @JvmField val width: Int,
      @JvmField val height: Int,
      @JvmField val pixelWidthHeightRatio: Float,
      @JvmField val separateColorPlaneFlag: Boolean,
      @JvmField val frameMbsOnlyFlag: Boolean,
      @JvmField val frameNumLength: Int,
      @JvmField val picOrderCountType: Int,
      @JvmField val picOrderCntLsbLength: Int,
      @JvmField val deltaPicOrderAlwaysZeroFlag: Boolean
  )

  /** Holds data parsed from a H.265 sequence parameter set NAL unit. */
  class H265SpsData(
      @JvmField val generalProfileSpace: Int,
      @JvmField val generalTierFlag: Boolean,
      @JvmField val generalProfileIdc: Int,
      @JvmField val generalProfileCompatibilityFlags: Int,
      @JvmField val constraintBytes: IntArray,
      @JvmField val generalLevelIdc: Int,
      @JvmField val seqParameterSetId: Int,
      @JvmField val width: Int,
      @JvmField val height: Int,
      @JvmField val pixelWidthHeightRatio: Float
  )

  /** Holds data parsed from a picture parameter set NAL unit. */
  class PpsData(
      @JvmField val picParameterSetId: Int,
      @JvmField val seqParameterSetId: Int,
      @JvmField val bottomFieldPicOrderInFramePresentFlag: Boolean
  )

  /** Four initial bytes that must prefix NAL units for decoding. */
  @JvmField
  val NAL_START_CODE = byteArrayOf(0, 0, 0, 1)

  /** Value for aspect_ratio_idc indicating an extended aspect ratio, in H.264 and H.265 SPSs. */
  const val EXTENDED_SAR = 0xFF

  /** Aspect ratios indexed by aspect_ratio_idc, in H.264 and H.265 SPSs. */
  @JvmField
  val ASPECT_RATIO_IDC_VALUES = floatArrayOf(
      1f, 1f, 12f / 11f, 10f / 11f, 16f / 11f, 40f / 33f, 24f / 11f, 20f / 11f, 32f / 11f,
      80f / 33f, 18f / 11f, 15f / 11f, 64f / 33f, 160f / 99f, 4f / 3f, 3f / 2f, 2f
  )

  private const val H264_NAL_UNIT_TYPE_SEI = 6
  private const val H264_NAL_UNIT_TYPE_SPS = 7
  private const val H265_NAL_UNIT_TYPE_PREFIX_SEI = 39

  private val scratchEscapePositionsLock = Any()
  private var scratchEscapePositions = IntArray(10)

  @JvmStatic
  fun unescapeStream(data: ByteArray, limit: Int): Int {
    synchronized(scratchEscapePositionsLock) {
      var position = 0
      var scratchEscapeCount = 0
      while (position < limit) {
        position = findNextUnescapeIndex(data, position, limit)
        if (position < limit) {
          if (scratchEscapePositions.size <= scratchEscapeCount) {
            scratchEscapePositions = scratchEscapePositions.copyOf(scratchEscapePositions.size * 2)
          }
          scratchEscapePositions[scratchEscapeCount++] = position
          position += 3
        }
      }

      val unescapedLength = limit - scratchEscapeCount
      var escapedPosition = 0
      var unescapedPosition = 0
      for (i in 0 until scratchEscapeCount) {
        val nextEscapePosition = scratchEscapePositions[i]
        val copyLength = nextEscapePosition - escapedPosition
        System.arraycopy(data, escapedPosition, data, unescapedPosition, copyLength)
        unescapedPosition += copyLength
        data[unescapedPosition++] = 0
        data[unescapedPosition++] = 0
        escapedPosition += copyLength + 3
      }

      val remainingLength = unescapedLength - unescapedPosition
      System.arraycopy(data, escapedPosition, data, unescapedPosition, remainingLength)
      return unescapedLength
    }
  }

  @JvmStatic
  fun discardToSps(data: ByteBuffer) {
    val length = data.position()
    var consecutiveZeros = 0
    var offset = 0
    while (offset + 1 < length) {
      val value = data.get(offset).toInt() and 0xFF
      if (consecutiveZeros == 3) {
        if (value == 1 && (data.get(offset + 1).toInt() and 0x1F) == H264_NAL_UNIT_TYPE_SPS) {
          val offsetData = data.duplicate()
          offsetData.position(offset - 3)
          offsetData.limit(length)
          data.position(0)
          data.put(offsetData)
          return
        }
      } else if (value == 0) {
        consecutiveZeros++
      }
      if (value != 0) {
        consecutiveZeros = 0
      }
      offset++
    }
    data.clear()
  }

  @JvmStatic
  fun isNalUnitSei(mimeType: String?, nalUnitHeaderFirstByte: Byte): Boolean {
    return (MimeTypes.VIDEO_H264 == mimeType && (nalUnitHeaderFirstByte.toInt() and 0x1F) == H264_NAL_UNIT_TYPE_SEI) ||
        (MimeTypes.VIDEO_H265 == mimeType && ((nalUnitHeaderFirstByte.toInt() and 0x7E) shr 1) == H265_NAL_UNIT_TYPE_PREFIX_SEI)
  }

  @JvmStatic
  fun getNalUnitType(data: ByteArray, offset: Int): Int {
    return data[offset + 3].toInt() and 0x1F
  }

  @JvmStatic
  fun getH265NalUnitType(data: ByteArray, offset: Int): Int {
    return (data[offset + 3].toInt() and 0x7E) shr 1
  }

  @JvmStatic
  fun parseSpsNalUnit(nalData: ByteArray, nalOffset: Int, nalLimit: Int): SpsData {
    return parseSpsNalUnitPayload(nalData, nalOffset + 1, nalLimit)
  }

  @JvmStatic
  fun parseSpsNalUnitPayload(nalData: ByteArray, nalOffset: Int, nalLimit: Int): SpsData {
    val data = ParsableNalUnitBitArray(nalData, nalOffset, nalLimit)
    val profileIdc = data.readBits(8)
    val constraintsFlagsAndReservedZero2Bits = data.readBits(8)
    val levelIdc = data.readBits(8)
    val seqParameterSetId = data.readUnsignedExpGolombCodedInt()

    var chromaFormatIdc = 1
    var separateColorPlaneFlag = false
    if (profileIdc == 100 ||
        profileIdc == 110 ||
        profileIdc == 122 ||
        profileIdc == 244 ||
        profileIdc == 44 ||
        profileIdc == 83 ||
        profileIdc == 86 ||
        profileIdc == 118 ||
        profileIdc == 128 ||
        profileIdc == 138) {
      chromaFormatIdc = data.readUnsignedExpGolombCodedInt()
      if (chromaFormatIdc == 3) {
        separateColorPlaneFlag = data.readBit()
      }
      data.readUnsignedExpGolombCodedInt()
      data.readUnsignedExpGolombCodedInt()
      data.skipBit()
      val seqScalingMatrixPresentFlag = data.readBit()
      if (seqScalingMatrixPresentFlag) {
        val limit = if (chromaFormatIdc != 3) 8 else 12
        for (i in 0 until limit) {
          val seqScalingListPresentFlag = data.readBit()
          if (seqScalingListPresentFlag) {
            skipScalingList(data, if (i < 6) 16 else 64)
          }
        }
      }
    }

    val frameNumLength = data.readUnsignedExpGolombCodedInt() + 4
    val picOrderCntType = data.readUnsignedExpGolombCodedInt()
    var picOrderCntLsbLength = 0
    var deltaPicOrderAlwaysZeroFlag = false
    if (picOrderCntType == 0) {
      picOrderCntLsbLength = data.readUnsignedExpGolombCodedInt() + 4
    } else if (picOrderCntType == 1) {
      deltaPicOrderAlwaysZeroFlag = data.readBit()
      data.readSignedExpGolombCodedInt()
      data.readSignedExpGolombCodedInt()
      val numRefFramesInPicOrderCntCycle = data.readUnsignedExpGolombCodedInt().toLong()
      for (i in 0 until numRefFramesInPicOrderCntCycle) {
        data.readUnsignedExpGolombCodedInt()
      }
    }
    val maxNumRefFrames = data.readUnsignedExpGolombCodedInt()
    data.skipBit()

    val picWidthInMbs = data.readUnsignedExpGolombCodedInt() + 1
    val picHeightInMapUnits = data.readUnsignedExpGolombCodedInt() + 1
    val frameMbsOnlyFlag = data.readBit()
    val frameHeightInMbs = (2 - if (frameMbsOnlyFlag) 1 else 0) * picHeightInMapUnits
    if (!frameMbsOnlyFlag) {
      data.skipBit()
    }

    data.skipBit()
    var frameWidth = picWidthInMbs * 16
    var frameHeight = frameHeightInMbs * 16
    val frameCroppingFlag = data.readBit()
    if (frameCroppingFlag) {
      val frameCropLeftOffset = data.readUnsignedExpGolombCodedInt()
      val frameCropRightOffset = data.readUnsignedExpGolombCodedInt()
      val frameCropTopOffset = data.readUnsignedExpGolombCodedInt()
      val frameCropBottomOffset = data.readUnsignedExpGolombCodedInt()
      val cropUnitX: Int
      val cropUnitY: Int
      if (chromaFormatIdc == 0) {
        cropUnitX = 1
        cropUnitY = 2 - if (frameMbsOnlyFlag) 1 else 0
      } else {
        val subWidthC = if (chromaFormatIdc == 3) 1 else 2
        val subHeightC = if (chromaFormatIdc == 1) 2 else 1
        cropUnitX = subWidthC
        cropUnitY = subHeightC * (2 - if (frameMbsOnlyFlag) 1 else 0)
      }
      frameWidth -= (frameCropLeftOffset + frameCropRightOffset) * cropUnitX
      frameHeight -= (frameCropTopOffset + frameCropBottomOffset) * cropUnitY
    }

    var pixelWidthHeightRatio = 1f
    val vuiParametersPresentFlag = data.readBit()
    if (vuiParametersPresentFlag) {
      val aspectRatioInfoPresentFlag = data.readBit()
      if (aspectRatioInfoPresentFlag) {
        val aspectRatioIdc = data.readBits(8)
        if (aspectRatioIdc == EXTENDED_SAR) {
          val sarWidth = data.readBits(16)
          val sarHeight = data.readBits(16)
          if (sarWidth != 0 && sarHeight != 0) {
            pixelWidthHeightRatio = sarWidth.toFloat() / sarHeight
          }
        } else if (aspectRatioIdc < ASPECT_RATIO_IDC_VALUES.size) {
          pixelWidthHeightRatio = ASPECT_RATIO_IDC_VALUES[aspectRatioIdc]
        } else {
          Log.w(TAG, "Unexpected aspect_ratio_idc value: $aspectRatioIdc")
        }
      }
    }

    return SpsData(
        profileIdc,
        constraintsFlagsAndReservedZero2Bits,
        levelIdc,
        seqParameterSetId,
        maxNumRefFrames,
        frameWidth,
        frameHeight,
        pixelWidthHeightRatio,
        separateColorPlaneFlag,
        frameMbsOnlyFlag,
        frameNumLength,
        picOrderCntType,
        picOrderCntLsbLength,
        deltaPicOrderAlwaysZeroFlag)
  }

  @JvmStatic
  fun parseH265SpsNalUnit(nalData: ByteArray, nalOffset: Int, nalLimit: Int): H265SpsData {
    return parseH265SpsNalUnitPayload(nalData, nalOffset + 2, nalLimit)
  }

  @JvmStatic
  fun parseH265SpsNalUnitPayload(
      nalData: ByteArray, nalOffset: Int, nalLimit: Int
  ): H265SpsData {
    val data = ParsableNalUnitBitArray(nalData, nalOffset, nalLimit)
    data.skipBits(4)
    val maxSubLayersMinus1 = data.readBits(3)
    data.skipBit()
    val generalProfileSpace = data.readBits(2)
    val generalTierFlag = data.readBit()
    val generalProfileIdc = data.readBits(5)
    var generalProfileCompatibilityFlags = 0
    for (i in 0 until 32) {
      if (data.readBit()) {
        generalProfileCompatibilityFlags = generalProfileCompatibilityFlags or (1 shl i)
      }
    }
    val constraintBytes = IntArray(6)
    for (i in constraintBytes.indices) {
      constraintBytes[i] = data.readBits(8)
    }
    val generalLevelIdc = data.readBits(8)
    var toSkip = 0
    for (i in 0 until maxSubLayersMinus1) {
      if (data.readBit()) {
        toSkip += 89
      }
      if (data.readBit()) {
        toSkip += 8
      }
    }
    data.skipBits(toSkip)
    if (maxSubLayersMinus1 > 0) {
      data.skipBits(2 * (8 - maxSubLayersMinus1))
    }
    val seqParameterSetId = data.readUnsignedExpGolombCodedInt()
    val chromaFormatIdc = data.readUnsignedExpGolombCodedInt()
    if (chromaFormatIdc == 3) {
      data.skipBit()
    }
    var frameWidth = data.readUnsignedExpGolombCodedInt()
    var frameHeight = data.readUnsignedExpGolombCodedInt()
    if (data.readBit()) {
      val confWinLeftOffset = data.readUnsignedExpGolombCodedInt()
      val confWinRightOffset = data.readUnsignedExpGolombCodedInt()
      val confWinTopOffset = data.readUnsignedExpGolombCodedInt()
      val confWinBottomOffset = data.readUnsignedExpGolombCodedInt()
      val subWidthC = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
      val subHeightC = if (chromaFormatIdc == 1) 2 else 1
      frameWidth -= subWidthC * (confWinLeftOffset + confWinRightOffset)
      frameHeight -= subHeightC * (confWinTopOffset + confWinBottomOffset)
    }
    data.readUnsignedExpGolombCodedInt()
    data.readUnsignedExpGolombCodedInt()
    val log2MaxPicOrderCntLsbMinus4 = data.readUnsignedExpGolombCodedInt()
    val startI = if (data.readBit()) 0 else maxSubLayersMinus1
    for (i in startI..maxSubLayersMinus1) {
      data.readUnsignedExpGolombCodedInt()
      data.readUnsignedExpGolombCodedInt()
      data.readUnsignedExpGolombCodedInt()
    }
    data.readUnsignedExpGolombCodedInt()
    data.readUnsignedExpGolombCodedInt()
    data.readUnsignedExpGolombCodedInt()
    data.readUnsignedExpGolombCodedInt()
    data.readUnsignedExpGolombCodedInt()
    data.readUnsignedExpGolombCodedInt()
    val scalingListEnabled = data.readBit()
    if (scalingListEnabled && data.readBit()) {
      skipH265ScalingList(data)
    }
    data.skipBits(2)
    if (data.readBit()) {
      data.skipBits(8)
      data.readUnsignedExpGolombCodedInt()
      data.readUnsignedExpGolombCodedInt()
      data.skipBit()
    }
    skipShortTermReferencePictureSets(data)
    if (data.readBit()) {
      val count = data.readUnsignedExpGolombCodedInt()
      for (i in 0 until count) {
        val ltRefPicPocLsbSpsLength = log2MaxPicOrderCntLsbMinus4 + 4
        data.skipBits(ltRefPicPocLsbSpsLength + 1)
      }
    }
    data.skipBits(2)
    var pixelWidthHeightRatio = 1f
    if (data.readBit()) {
      if (data.readBit()) {
        val aspectRatioIdc = data.readBits(8)
        if (aspectRatioIdc == EXTENDED_SAR) {
          val sarWidth = data.readBits(16)
          val sarHeight = data.readBits(16)
          if (sarWidth != 0 && sarHeight != 0) {
            pixelWidthHeightRatio = sarWidth.toFloat() / sarHeight
          }
        } else if (aspectRatioIdc < ASPECT_RATIO_IDC_VALUES.size) {
          pixelWidthHeightRatio = ASPECT_RATIO_IDC_VALUES[aspectRatioIdc]
        } else {
          Log.w(TAG, "Unexpected aspect_ratio_idc value: $aspectRatioIdc")
        }
      }
      if (data.readBit()) {
        data.skipBit()
      }
      if (data.readBit()) {
        data.skipBits(4)
        if (data.readBit()) {
          data.skipBits(24)
        }
      }
      if (data.readBit()) {
        data.readUnsignedExpGolombCodedInt()
        data.readUnsignedExpGolombCodedInt()
      }
      data.skipBit()
      if (data.readBit()) {
        frameHeight *= 2
      }
    }

    return H265SpsData(
        generalProfileSpace,
        generalTierFlag,
        generalProfileIdc,
        generalProfileCompatibilityFlags,
        constraintBytes,
        generalLevelIdc,
        seqParameterSetId,
        frameWidth,
        frameHeight,
        pixelWidthHeightRatio)
  }

  @JvmStatic
  fun parsePpsNalUnit(nalData: ByteArray, nalOffset: Int, nalLimit: Int): PpsData {
    return parsePpsNalUnitPayload(nalData, nalOffset + 1, nalLimit)
  }

  @JvmStatic
  fun parsePpsNalUnitPayload(nalData: ByteArray, nalOffset: Int, nalLimit: Int): PpsData {
    val data = ParsableNalUnitBitArray(nalData, nalOffset, nalLimit)
    val picParameterSetId = data.readUnsignedExpGolombCodedInt()
    val seqParameterSetId = data.readUnsignedExpGolombCodedInt()
    data.skipBit()
    val bottomFieldPicOrderInFramePresentFlag = data.readBit()
    return PpsData(picParameterSetId, seqParameterSetId, bottomFieldPicOrderInFramePresentFlag)
  }

  @JvmStatic
  fun findNalUnit(
      data: ByteArray, startOffset: Int, endOffset: Int, prefixFlags: BooleanArray
  ): Int {
    val length = endOffset - startOffset
    checkState(length >= 0)
    if (length == 0) {
      return endOffset
    }

    if (prefixFlags[0]) {
      clearPrefixFlags(prefixFlags)
      return startOffset - 3
    } else if (length > 1 && prefixFlags[1] && data[startOffset] == 1.toByte()) {
      clearPrefixFlags(prefixFlags)
      return startOffset - 2
    } else if (length > 2 &&
        prefixFlags[2] &&
        data[startOffset] == 0.toByte() &&
        data[startOffset + 1] == 1.toByte()) {
      clearPrefixFlags(prefixFlags)
      return startOffset - 1
    }

    val limit = endOffset - 1
    var i = startOffset + 2
    while (i < limit) {
      if ((data[i].toInt() and 0xFE) != 0) {
        // Do nothing
      } else if (data[i - 2] == 0.toByte() && data[i - 1] == 0.toByte() && data[i] == 1.toByte()) {
        clearPrefixFlags(prefixFlags)
        return i - 2
      } else {
        i -= 2
      }
      i += 3
    }

    prefixFlags[0] = if (length > 2) (data[endOffset - 3] == 0.toByte() && data[endOffset - 2] == 0.toByte() && data[endOffset - 1] == 1.toByte()) else if (length == 2) (prefixFlags[2] && data[endOffset - 2] == 0.toByte() && data[endOffset - 1] == 1.toByte()) else (prefixFlags[1] && data[endOffset - 1] == 1.toByte())
    prefixFlags[1] = if (length > 1) data[endOffset - 2] == 0.toByte() && data[endOffset - 1] == 0.toByte() else prefixFlags[2] && data[endOffset - 1] == 0.toByte()
    prefixFlags[2] = data[endOffset - 1] == 0.toByte()

    return endOffset
  }

  @JvmStatic
  fun clearPrefixFlags(prefixFlags: BooleanArray) {
    prefixFlags[0] = false
    prefixFlags[1] = false
    prefixFlags[2] = false
  }

  private fun findNextUnescapeIndex(bytes: ByteArray, offset: Int, limit: Int): Int {
    for (i in offset until limit - 2) {
      if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() && bytes[i + 2] == 3.toByte()) {
        return i
      }
    }
    return limit
  }

  private fun skipScalingList(bitArray: ParsableNalUnitBitArray, size: Int) {
    var lastScale = 8
    var nextScale = 8
    for (i in 0 until size) {
      if (nextScale != 0) {
        val deltaScale = bitArray.readSignedExpGolombCodedInt()
        nextScale = (lastScale + deltaScale + 256) % 256
      }
      lastScale = if (nextScale == 0) lastScale else nextScale
    }
  }

  private fun skipH265ScalingList(bitArray: ParsableNalUnitBitArray) {
    for (sizeId in 0 until 4) {
      var matrixId = 0
      while (matrixId < 6) {
        if (!bitArray.readBit()) {
          bitArray.readUnsignedExpGolombCodedInt()
        } else {
          val coefNum = min(64, 1 shl (4 + (sizeId shl 1)))
          if (sizeId > 1) {
            bitArray.readSignedExpGolombCodedInt()
          }
          for (i in 0 until coefNum) {
            bitArray.readSignedExpGolombCodedInt()
          }
        }
        matrixId += if (sizeId == 3) 3 else 1
      }
    }
  }

  private fun skipShortTermReferencePictureSets(bitArray: ParsableNalUnitBitArray) {
    val numShortTermRefPicSets = bitArray.readUnsignedExpGolombCodedInt()
    var previousNumNegativePics = C.INDEX_UNSET
    var previousNumPositivePics = C.INDEX_UNSET
    var previousDeltaPocS0 = IntArray(0)
    var previousDeltaPocS1 = IntArray(0)
    for (stRpsIdx in 0 until numShortTermRefPicSets) {
      var numNegativePics: Int
      var numPositivePics: Int
      var deltaPocS0: IntArray
      var deltaPocS1: IntArray

      val interRefPicSetPredictionFlag = stRpsIdx != 0 && bitArray.readBit()
      if (interRefPicSetPredictionFlag) {
        val previousNumDeltaPocs = previousNumNegativePics + previousNumPositivePics

        val deltaRpsSign = if (bitArray.readBit()) 1 else 0
        val absDeltaRps = bitArray.readUnsignedExpGolombCodedInt() + 1
        val deltaRps = (1 - 2 * deltaRpsSign) * absDeltaRps

        val useDeltaFlags = BooleanArray(previousNumDeltaPocs + 1)
        for (j in 0..previousNumDeltaPocs) {
          if (!bitArray.readBit()) {
            useDeltaFlags[j] = bitArray.readBit()
          } else {
            useDeltaFlags[j] = true
          }
        }

        var i = 0
        deltaPocS0 = IntArray(previousNumDeltaPocs + 1)
        deltaPocS1 = IntArray(previousNumDeltaPocs + 1)
        for (j in previousNumPositivePics - 1 downTo 0) {
          val dPoc = previousDeltaPocS1[j] + deltaRps
          if (dPoc < 0 && useDeltaFlags[previousNumNegativePics + j]) {
            deltaPocS0[i++] = dPoc
          }
        }
        if (deltaRps < 0 && useDeltaFlags[previousNumDeltaPocs]) {
          deltaPocS0[i++] = deltaRps
        }
        for (j in 0 until previousNumNegativePics) {
          val dPoc = previousDeltaPocS0[j] + deltaRps
          if (dPoc < 0 && useDeltaFlags[j]) {
            deltaPocS0[i++] = dPoc
          }
        }
        numNegativePics = i
        deltaPocS0 = deltaPocS0.copyOf(numNegativePics)

        i = 0
        for (j in previousNumNegativePics - 1 downTo 0) {
          val dPoc = previousDeltaPocS0[j] + deltaRps
          if (dPoc > 0 && useDeltaFlags[j]) {
            deltaPocS1[i++] = dPoc
          }
        }
        if (deltaRps > 0 && useDeltaFlags[previousNumDeltaPocs]) {
          deltaPocS1[i++] = deltaRps
        }
        for (j in 0 until previousNumPositivePics) {
          val dPoc = previousDeltaPocS1[j] + deltaRps
          if (dPoc > 0 && useDeltaFlags[previousNumNegativePics + j]) {
            deltaPocS1[i++] = dPoc
          }
        }
        numPositivePics = i
        deltaPocS1 = deltaPocS1.copyOf(numPositivePics)
      } else {
        numNegativePics = bitArray.readUnsignedExpGolombCodedInt()
        numPositivePics = bitArray.readUnsignedExpGolombCodedInt()
        deltaPocS0 = IntArray(numNegativePics)
        for (i in 0 until numNegativePics) {
          deltaPocS0[i] = bitArray.readUnsignedExpGolombCodedInt() + 1
          bitArray.skipBit()
        }
        deltaPocS1 = IntArray(numPositivePics)
        for (i in 0 until numPositivePics) {
          deltaPocS1[i] = bitArray.readUnsignedExpGolombCodedInt() + 1
          bitArray.skipBit()
        }
      }
      previousNumNegativePics = numNegativePics
      previousNumPositivePics = numPositivePics
      previousDeltaPocS0 = deltaPocS0
      previousDeltaPocS1 = deltaPocS1
    }
  }
}
