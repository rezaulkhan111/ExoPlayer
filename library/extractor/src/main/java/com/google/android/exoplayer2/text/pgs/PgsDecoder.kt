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
package com.google.android.exoplayer2.text.pgs

import android.graphics.Bitmap
import com.google.android.exoplayer2.text.Cue
import com.google.android.exoplayer2.text.SimpleSubtitleDecoder
import com.google.android.exoplayer2.text.Subtitle
import com.google.android.exoplayer2.text.SubtitleDecoderException
import com.google.android.exoplayer2.util.ParsableByteArray
import com.google.android.exoplayer2.util.Util
import java.util.ArrayList
import java.util.Arrays
import java.util.zip.Inflater
import kotlin.math.min

/** A [SimpleSubtitleDecoder] for PGS subtitles. */
class PgsDecoder : SimpleSubtitleDecoder("PgsDecoder") {

  private val buffer: ParsableByteArray = ParsableByteArray()
  private val inflatedBuffer: ParsableByteArray = ParsableByteArray()
  private val cueBuilder: CueBuilder = CueBuilder()

  private var inflater: Inflater? = null

  @Throws(SubtitleDecoderException::class)
  override fun decode(data: ByteArray, length: Int, reset: Boolean): Subtitle {
    buffer.reset(data, length)
    maybeInflateData(buffer)
    cueBuilder.reset()
    val cues = ArrayList<Cue>()
    while (buffer.bytesLeft() >= 3) {
      val cue = readNextSection(buffer, cueBuilder)
      if (cue != null) {
        cues.add(cue)
      }
    }
    return PgsSubtitle(cues)
  }

  private fun maybeInflateData(buffer: ParsableByteArray) {
    if (buffer.bytesLeft() > 0 && buffer.peekUnsignedByte() == INFLATE_HEADER.toInt()) {
      if (inflater == null) {
        inflater = Inflater()
      }
      if (Util.inflate(buffer, inflatedBuffer, inflater)) {
        buffer.reset(inflatedBuffer.data!!, inflatedBuffer.limit())
      }
    }
  }

  private class CueBuilder {

    private val bitmapData: ParsableByteArray = ParsableByteArray()
    private val colors: IntArray = IntArray(256)

    private var colorsSet = false
    private var planeWidth = 0
    private var planeHeight = 0
    private var bitmapX = 0
    private var bitmapY = 0
    private var bitmapWidth = 0
    private var bitmapHeight = 0

    fun parsePaletteSection(buffer: ParsableByteArray, sectionLength: Int) {
      if ((sectionLength % 5) != 2) {
        return
      }
      buffer.skipBytes(2)

      Arrays.fill(colors, 0)
      val entryCount = sectionLength / 5
      for (i in 0 until entryCount) {
        val index = buffer.readUnsignedByte()
        val y = buffer.readUnsignedByte()
        val cr = buffer.readUnsignedByte()
        val cb = buffer.readUnsignedByte()
        val a = buffer.readUnsignedByte()
        val r = (y + (1.40200 * (cr - 128))).toInt()
        val g = (y - (0.34414 * (cb - 128)) - (0.71414 * (cr - 128))).toInt()
        val b = (y + (1.77200 * (cb - 128))).toInt()
        colors[index] =
            (a shl 24) or
                (Util.constrainValue(r, 0, 255) shl 16) or
                (Util.constrainValue(g, 0, 255) shl 8) or
                Util.constrainValue(b, 0, 255)
      }
      colorsSet = true
    }

    fun parseBitmapSection(buffer: ParsableByteArray, sectionLength: Int) {
      var remainingLength = sectionLength
      if (remainingLength < 4) {
        return
      }
      buffer.skipBytes(3)
      val isBaseSection = (0x80 and buffer.readUnsignedByte()) != 0
      remainingLength -= 4

      if (isBaseSection) {
        if (remainingLength < 7) {
          return
        }
        val totalLength = buffer.readUnsignedInt24()
        if (totalLength < 4) {
          return
        }
        bitmapWidth = buffer.readUnsignedShort()
        bitmapHeight = buffer.readUnsignedShort()
        bitmapData.reset(totalLength - 4)
        remainingLength -= 7
      }

      val position = bitmapData.getPosition()
      val limit = bitmapData.limit()
      if (position < limit && remainingLength > 0) {
        val bytesToRead = min(remainingLength, limit - position)
        buffer.readBytes(bitmapData.data!!, position, bytesToRead)
        bitmapData.setPosition(position + bytesToRead)
      }
    }

    fun parseIdentifierSection(buffer: ParsableByteArray, sectionLength: Int) {
      if (sectionLength < 19) {
        return
      }
      planeWidth = buffer.readUnsignedShort()
      planeHeight = buffer.readUnsignedShort()
      buffer.skipBytes(11)
      bitmapX = buffer.readUnsignedShort()
      bitmapY = buffer.readUnsignedShort()
    }

    fun build(): Cue? {
      if (planeWidth == 0 ||
          planeHeight == 0 ||
          bitmapWidth == 0 ||
          bitmapHeight == 0 ||
          bitmapData.limit() == 0 ||
          bitmapData.getPosition() != bitmapData.limit() ||
          !colorsSet) {
        return null
      }
      bitmapData.setPosition(0)
      val argbBitmapData = IntArray(bitmapWidth * bitmapHeight)
      var argbBitmapDataIndex = 0
      while (argbBitmapDataIndex < argbBitmapData.size) {
        val colorIndex = bitmapData.readUnsignedByte()
        if (colorIndex != 0) {
          argbBitmapData[argbBitmapDataIndex++] = colors[colorIndex]
        } else {
          val switchBits = bitmapData.readUnsignedByte()
          if (switchBits != 0) {
            val runLength =
                if ((switchBits and 0x40) == 0)
                  (switchBits and 0x3F)
                else (((switchBits and 0x3F) shl 8) or bitmapData.readUnsignedByte())
            val color = if ((switchBits and 0x80) == 0) 0 else colors[bitmapData.readUnsignedByte()]
            Arrays.fill(
                argbBitmapData, argbBitmapDataIndex, argbBitmapDataIndex + runLength, color)
            argbBitmapDataIndex += runLength
          }
        }
      }
      val bitmap =
          Bitmap.createBitmap(argbBitmapData, bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)
      return Cue.Builder()
          .setBitmap(bitmap)
          .setPosition(bitmapX.toFloat() / planeWidth)
          .setPositionAnchor(Cue.ANCHOR_TYPE_START)
          .setLine(bitmapY.toFloat() / planeHeight, Cue.LINE_TYPE_FRACTION)
          .setLineAnchor(Cue.ANCHOR_TYPE_START)
          .setSize(bitmapWidth.toFloat() / planeWidth)
          .setBitmapHeight(bitmapHeight.toFloat() / planeHeight)
          .build()
    }

    fun reset() {
      planeWidth = 0
      planeHeight = 0
      bitmapX = 0
      bitmapY = 0
      bitmapWidth = 0
      bitmapHeight = 0
      bitmapData.reset(0)
      colorsSet = false
    }
  }

  companion object {
    private const val SECTION_TYPE_PALETTE = 0x14
    private const val SECTION_TYPE_BITMAP_PICTURE = 0x15
    private const val SECTION_TYPE_IDENTIFIER = 0x16
    private const val SECTION_TYPE_END = 0x80

    private const val INFLATE_HEADER: Byte = 0x78

    private fun readNextSection(buffer: ParsableByteArray, cueBuilder: CueBuilder): Cue? {
      val limit = buffer.limit()
      val sectionType = buffer.readUnsignedByte()
      val sectionLength = buffer.readUnsignedShort()

      val nextSectionPosition = buffer.getPosition() + sectionLength
      if (nextSectionPosition > limit) {
        buffer.setPosition(limit)
        return null
      }

      var cue: Cue? = null
      when (sectionType) {
        SECTION_TYPE_PALETTE -> cueBuilder.parsePaletteSection(buffer, sectionLength)
        SECTION_TYPE_BITMAP_PICTURE -> cueBuilder.parseBitmapSection(buffer, sectionLength)
        SECTION_TYPE_IDENTIFIER -> cueBuilder.parseIdentifierSection(buffer, sectionLength)
        SECTION_TYPE_END -> {
          cue = cueBuilder.build()
          cueBuilder.reset()
        }
        else -> {}
      }

      buffer.setPosition(nextSectionPosition)
      return cue
    }
  }
}
