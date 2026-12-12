/*
 * Copyright (C) 2017 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.android.exoplayer2.text.dvb

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.util.SparseArray
import com.google.android.exoplayer2.text.Cue
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.ParsableBitArray
import com.google.android.exoplayer2.util.Util
import java.util.ArrayList
import kotlin.math.min

/** Parses [Cue]s from a DVB subtitle bitstream. */
internal class DvbParser(subtitlePageId: Int, ancillaryPageId: Int) {

  private val defaultPaint: Paint = Paint().apply {
    style = Paint.Style.FILL_AND_STROKE
    xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
    pathEffect = null
  }
  private val fillRegionPaint: Paint = Paint().apply {
    style = Paint.Style.FILL
    xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OVER)
    pathEffect = null
  }
  private val canvas: Canvas = Canvas()
  private val defaultDisplayDefinition: DisplayDefinition = DisplayDefinition(719, 575, 0, 719, 0, 575)
  private val defaultClutDefinition: ClutDefinition =
      ClutDefinition(
          0,
          generateDefault2BitClutEntries(),
          generateDefault4BitClutEntries(),
          generateDefault8BitClutEntries())
  private val subtitleService: SubtitleService = SubtitleService(subtitlePageId, ancillaryPageId)

  private var bitmap: Bitmap? = null

  /** Resets the parser. */
  fun reset() {
    subtitleService.reset()
  }

  /**
   * Decodes a subtitling packet, returning a list of parsed [Cue]s.
   *
   * @param data The subtitling packet data to decode.
   * @param limit The limit in `data` at which to stop decoding.
   * @return The parsed [Cue]s.
   */
  fun decode(data: ByteArray, limit: Int): List<Cue> {
    val dataBitArray = ParsableBitArray(data, limit)
    while (dataBitArray.bitsLeft() >= 48 && dataBitArray.readBits(8) == 0x0F) {
      parseSubtitlingSegment(dataBitArray, subtitleService)
    }

    val pageComposition = subtitleService.pageComposition ?: return emptyList()

    val displayDefinition = subtitleService.displayDefinition ?: defaultDisplayDefinition
    var currentBitmap = bitmap
    if (currentBitmap == null ||
        displayDefinition.width + 1 != currentBitmap.width ||
        displayDefinition.height + 1 != currentBitmap.height) {
      currentBitmap =
          Bitmap.createBitmap(
              displayDefinition.width + 1, displayDefinition.height + 1, Bitmap.Config.ARGB_8888)
      bitmap = currentBitmap
      canvas.setBitmap(currentBitmap)
    }

    val cues = ArrayList<Cue>()
    val pageRegions = pageComposition.regions
    for (i in 0 until pageRegions.size()) {
      canvas.save()
      val pageRegion = pageRegions.valueAt(i)
      val regionId = pageRegions.keyAt(i)
      val regionComposition = subtitleService.regions.get(regionId) ?: continue

      val baseHorizontalAddress =
          pageRegion.horizontalAddress + displayDefinition.horizontalPositionMinimum
      val baseVerticalAddress =
          pageRegion.verticalAddress + displayDefinition.verticalPositionMinimum
      val clipRight =
          min(
              baseHorizontalAddress + regionComposition.width,
              displayDefinition.horizontalPositionMaximum)
      val clipBottom =
          min(
              baseVerticalAddress + regionComposition.height,
              displayDefinition.verticalPositionMaximum)
      canvas.clipRect(baseHorizontalAddress, baseVerticalAddress, clipRight, clipBottom)
      var clutDefinition = subtitleService.cluts.get(regionComposition.clutId)
      if (clutDefinition == null) {
        clutDefinition = subtitleService.ancillaryCluts.get(regionComposition.clutId)
        if (clutDefinition == null) {
          clutDefinition = defaultClutDefinition
        }
      }

      val regionObjects = regionComposition.regionObjects
      for (j in 0 until regionObjects.size()) {
        val objectId = regionObjects.keyAt(j)
        val regionObject = regionObjects.valueAt(j)
        var objectData = subtitleService.objects.get(objectId)
        if (objectData == null) {
          objectData = subtitleService.ancillaryObjects.get(objectId)
        }
        if (objectData != null) {
          val paint = if (objectData.nonModifyingColorFlag) null else defaultPaint
          paintPixelDataSubBlocks(
              objectData,
              clutDefinition,
              regionComposition.depth,
              baseHorizontalAddress + regionObject.horizontalPosition,
              baseVerticalAddress + regionObject.verticalPosition,
              paint,
              canvas)
        }
      }

      if (regionComposition.fillFlag) {
        val color: Int = when (regionComposition.depth) {
          REGION_DEPTH_8_BIT -> clutDefinition.clutEntries8Bit[regionComposition.pixelCode8Bit]
          REGION_DEPTH_4_BIT -> clutDefinition.clutEntries4Bit[regionComposition.pixelCode4Bit]
          else -> clutDefinition.clutEntries2Bit[regionComposition.pixelCode2Bit]
        }
        fillRegionPaint.color = color
        canvas.drawRect(
            baseHorizontalAddress.toFloat(),
            baseVerticalAddress.toFloat(),
            (baseHorizontalAddress + regionComposition.width).toFloat(),
            (baseVerticalAddress + regionComposition.height).toFloat(),
            fillRegionPaint)
      }

      cues.add(
          Cue.Builder()
              .setBitmap(
                  Bitmap.createBitmap(
                      currentBitmap,
                      baseHorizontalAddress,
                      baseVerticalAddress,
                      regionComposition.width,
                      regionComposition.height))
              .setPosition(baseHorizontalAddress.toFloat() / displayDefinition.width)
              .setPositionAnchor(Cue.ANCHOR_TYPE_START)
              .setLine(
                  baseVerticalAddress.toFloat() / displayDefinition.height, Cue.LINE_TYPE_FRACTION)
              .setLineAnchor(Cue.ANCHOR_TYPE_START)
              .setSize(regionComposition.width.toFloat() / displayDefinition.width)
              .setBitmapHeight(regionComposition.height.toFloat() / displayDefinition.height)
              .build())

      canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
      canvas.restore()
    }

    return cues
  }

  companion object {

    private const val TAG = "DvbParser"

    private const val SEGMENT_TYPE_PAGE_COMPOSITION = 0x10
    private const val SEGMENT_TYPE_REGION_COMPOSITION = 0x11
    private const val SEGMENT_TYPE_CLUT_DEFINITION = 0x12
    private const val SEGMENT_TYPE_OBJECT_DATA = 0x13
    private const val SEGMENT_TYPE_DISPLAY_DEFINITION = 0x14

    private const val PAGE_STATE_NORMAL = 0

    private const val REGION_DEPTH_4_BIT = 2
    private const val REGION_DEPTH_8_BIT = 3

    private const val OBJECT_CODING_PIXELS = 0
    private const val OBJECT_CODING_STRING = 1

    private const val DATA_TYPE_2BP_CODE_STRING = 0x10
    private const val DATA_TYPE_4BP_CODE_STRING = 0x11
    private const val DATA_TYPE_8BP_CODE_STRING = 0x12
    private const val DATA_TYPE_24_TABLE_DATA = 0x20
    private const val DATA_TYPE_28_TABLE_DATA = 0x21
    private const val DATA_TYPE_48_TABLE_DATA = 0x22
    private const val DATA_TYPE_END_LINE = 0xF0

    private val defaultMap2To4 = byteArrayOf(0x00.toByte(), 0x07.toByte(), 0x08.toByte(), 0x0F.toByte())
    private val defaultMap2To8 = byteArrayOf(0x00.toByte(), 0x77.toByte(), 0x88.toByte(), 0xFF.toByte())
    private val defaultMap4To8 = byteArrayOf(
        0x00.toByte(), 0x11.toByte(), 0x22.toByte(), 0x33.toByte(),
        0x44.toByte(), 0x55.toByte(), 0x66.toByte(), 0x77.toByte(),
        0x88.toByte(), 0x99.toByte(), 0xAA.toByte(), 0xBB.toByte(),
        0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()
    )

    private fun parseSubtitlingSegment(data: ParsableBitArray, service: SubtitleService) {
      val segmentType = data.readBits(8)
      val pageId = data.readBits(16)
      val dataFieldLength = data.readBits(16)
      val dataFieldLimit = data.bytePosition + dataFieldLength

      if ((dataFieldLength * 8) > data.bitsLeft()) {
        Log.w(TAG, "Data field length exceeds limit")
        data.skipBits(data.bitsLeft())
        return
      }

      when (segmentType) {
        SEGMENT_TYPE_DISPLAY_DEFINITION -> {
          if (pageId == service.subtitlePageId) {
            service.displayDefinition = parseDisplayDefinition(data)
          }
        }
        SEGMENT_TYPE_PAGE_COMPOSITION -> {
          if (pageId == service.subtitlePageId) {
            val current = service.pageComposition
            val pageComposition = parsePageComposition(data, dataFieldLength)
            if (pageComposition.state != PAGE_STATE_NORMAL) {
              service.pageComposition = pageComposition
              service.regions.clear()
              service.cluts.clear()
              service.objects.clear()
            } else if (current != null && current.version != pageComposition.version) {
              service.pageComposition = pageComposition
            }
          }
        }
        SEGMENT_TYPE_REGION_COMPOSITION -> {
          val pageComposition = service.pageComposition
          if (pageId == service.subtitlePageId && pageComposition != null) {
            val regionComposition = parseRegionComposition(data, dataFieldLength)
            if (pageComposition.state == PAGE_STATE_NORMAL) {
              val existingRegionComposition = service.regions.get(regionComposition.id)
              if (existingRegionComposition != null) {
                regionComposition.mergeFrom(existingRegionComposition)
              }
            }
            service.regions.put(regionComposition.id, regionComposition)
          }
        }
        SEGMENT_TYPE_CLUT_DEFINITION -> {
          if (pageId == service.subtitlePageId) {
            val clutDefinition = parseClutDefinition(data, dataFieldLength)
            service.cluts.put(clutDefinition.id, clutDefinition)
          } else if (pageId == service.ancillaryPageId) {
            val clutDefinition = parseClutDefinition(data, dataFieldLength)
            service.ancillaryCluts.put(clutDefinition.id, clutDefinition)
          }
        }
        SEGMENT_TYPE_OBJECT_DATA -> {
          if (pageId == service.subtitlePageId) {
            val objectData = parseObjectData(data)
            service.objects.put(objectData.id, objectData)
          } else if (pageId == service.ancillaryPageId) {
            val objectData = parseObjectData(data)
            service.ancillaryObjects.put(objectData.id, objectData)
          }
        }
        else -> {}
      }

      data.skipBytes(dataFieldLimit - data.bytePosition)
    }

    private fun parseDisplayDefinition(data: ParsableBitArray): DisplayDefinition {
      data.skipBits(4)
      val displayWindowFlag = data.readBit()
      data.skipBits(3)
      val width = data.readBits(16)
      val height = data.readBits(16)

      val horizontalPositionMinimum: Int
      val horizontalPositionMaximum: Int
      val verticalPositionMinimum: Int
      val verticalPositionMaximum: Int
      if (displayWindowFlag) {
        horizontalPositionMinimum = data.readBits(16)
        horizontalPositionMaximum = data.readBits(16)
        verticalPositionMinimum = data.readBits(16)
        verticalPositionMaximum = data.readBits(16)
      } else {
        horizontalPositionMinimum = 0
        horizontalPositionMaximum = width
        verticalPositionMinimum = 0
        verticalPositionMaximum = height
      }

      return DisplayDefinition(
          width,
          height,
          horizontalPositionMinimum,
          horizontalPositionMaximum,
          verticalPositionMinimum,
          verticalPositionMaximum)
    }

    private fun parsePageComposition(data: ParsableBitArray, length: Int): PageComposition {
      val timeoutSecs = data.readBits(8)
      val version = data.readBits(4)
      val state = data.readBits(2)
      data.skipBits(2)
      var remainingLength = length - 2

      val regions = SparseArray<PageRegion>()
      while (remainingLength > 0) {
        val regionId = data.readBits(8)
        data.skipBits(8)
        val regionHorizontalAddress = data.readBits(16)
        val regionVerticalAddress = data.readBits(16)
        remainingLength -= 6
        regions.put(regionId, PageRegion(regionHorizontalAddress, regionVerticalAddress))
      }

      return PageComposition(timeoutSecs, version, state, regions)
    }

    private fun parseRegionComposition(data: ParsableBitArray, length: Int): RegionComposition {
      val id = data.readBits(8)
      data.skipBits(4)
      val fillFlag = data.readBit()
      data.skipBits(3)
      val width = data.readBits(16)
      val height = data.readBits(16)
      val levelOfCompatibility = data.readBits(3)
      val depth = data.readBits(3)
      data.skipBits(2)
      val clutId = data.readBits(8)
      val pixelCode8Bit = data.readBits(8)
      val pixelCode4Bit = data.readBits(4)
      val pixelCode2Bit = data.readBits(2)
      data.skipBits(2)
      var remainingLength = length - 10

      val regionObjects = SparseArray<RegionObject>()
      while (remainingLength > 0) {
        val objectId = data.readBits(16)
        val objectType = data.readBits(2)
        val objectProvider = data.readBits(2)
        val objectHorizontalPosition = data.readBits(12)
        data.skipBits(4)
        val objectVerticalPosition = data.readBits(12)
        remainingLength -= 6

        var foregroundPixelCode = 0
        var backgroundPixelCode = 0
        if (objectType == 0x01 || objectType == 0x02) {
          foregroundPixelCode = data.readBits(8)
          backgroundPixelCode = data.readBits(8)
          remainingLength -= 2
        }

        regionObjects.put(
            objectId,
            RegionObject(
                objectType,
                objectProvider,
                objectHorizontalPosition,
                objectVerticalPosition,
                foregroundPixelCode,
                backgroundPixelCode))
      }

      return RegionComposition(
          id,
          fillFlag,
          width,
          height,
          levelOfCompatibility,
          depth,
          clutId,
          pixelCode8Bit,
          pixelCode4Bit,
          pixelCode2Bit,
          regionObjects)
    }

    private fun parseClutDefinition(data: ParsableBitArray, length: Int): ClutDefinition {
      val clutId = data.readBits(8)
      data.skipBits(8)
      var remainingLength = length - 2

      val clutEntries2Bit = generateDefault2BitClutEntries()
      val clutEntries4Bit = generateDefault4BitClutEntries()
      val clutEntries8Bit = generateDefault8BitClutEntries()

      while (remainingLength > 0) {
        val entryId = data.readBits(8)
        val entryFlags = data.readBits(8)
        remainingLength -= 2

        val clutEntries = if ((entryFlags and 0x80) != 0) {
          clutEntries2Bit
        } else if ((entryFlags and 0x40) != 0) {
          clutEntries4Bit
        } else {
          clutEntries8Bit
        }

        var y: Int
        var cr: Int
        var cb: Int
        var t: Int
        if ((entryFlags and 0x01) != 0) {
          y = data.readBits(8)
          cr = data.readBits(8)
          cb = data.readBits(8)
          t = data.readBits(8)
          remainingLength -= 4
        } else {
          y = data.readBits(6) shl 2
          cr = data.readBits(4) shl 4
          cb = data.readBits(4) shl 4
          t = data.readBits(2) shl 6
          remainingLength -= 2
        }

        if (y == 0x00) {
          cr = 0x00
          cb = 0x00
          t = 0xFF
        }

        val a = (0xFF - (t and 0xFF)).toByte().toInt() and 0xFF
        val r = (y + (1.40200 * (cr - 128))).toInt()
        val g = (y - (0.34414 * (cb - 128)) - (0.71414 * (cr - 128))).toInt()
        val b = (y + (1.77200 * (cb - 128))).toInt()
        clutEntries[entryId] =
            getColor(
                a,
                Util.constrainValue(r, 0, 255),
                Util.constrainValue(g, 0, 255),
                Util.constrainValue(b, 0, 255))
      }

      return ClutDefinition(clutId, clutEntries2Bit, clutEntries4Bit, clutEntries8Bit)
    }

    private fun parseObjectData(data: ParsableBitArray): ObjectData {
      val objectId = data.readBits(16)
      data.skipBits(4)
      val objectCodingMethod = data.readBits(2)
      val nonModifyingColorFlag = data.readBit()
      data.skipBits(1)

      var topFieldData = Util.EMPTY_BYTE_ARRAY
      var bottomFieldData = Util.EMPTY_BYTE_ARRAY

      if (objectCodingMethod == OBJECT_CODING_STRING) {
        val numberOfCodes = data.readBits(8)
        data.skipBits(numberOfCodes * 16)
      } else if (objectCodingMethod == OBJECT_CODING_PIXELS) {
        val topFieldDataLength = data.readBits(16)
        val bottomFieldDataLength = data.readBits(16)
        if (topFieldDataLength > 0) {
          topFieldData = ByteArray(topFieldDataLength)
          data.readBytes(topFieldData, 0, topFieldDataLength)
        }
        if (bottomFieldDataLength > 0) {
          bottomFieldData = ByteArray(bottomFieldDataLength)
          data.readBytes(bottomFieldData, 0, bottomFieldDataLength)
        } else {
          bottomFieldData = topFieldData
        }
      }

      return ObjectData(objectId, nonModifyingColorFlag, topFieldData, bottomFieldData)
    }

    private fun generateDefault2BitClutEntries(): IntArray {
      return intArrayOf(0x00000000, -0x1, -0x1000000, -0x808081)
    }

    private fun generateDefault4BitClutEntries(): IntArray {
      val entries = IntArray(16)
      entries[0] = 0x00000000
      for (i in 1 until entries.size) {
        if (i < 8) {
          entries[i] =
              getColor(
                  0xFF,
                  if ((i and 0x01) != 0) 0xFF else 0x00,
                  if ((i and 0x02) != 0) 0xFF else 0x00,
                  if ((i and 0x04) != 0) 0xFF else 0x00)
        } else {
          entries[i] =
              getColor(
                  0xFF,
                  if ((i and 0x01) != 0) 0x7F else 0x00,
                  if ((i and 0x02) != 0) 0x7F else 0x00,
                  if ((i and 0x04) != 0) 0x7F else 0x00)
        }
      }
      return entries
    }

    private fun generateDefault8BitClutEntries(): IntArray {
      val entries = IntArray(256)
      entries[0] = 0x00000000
      for (i in entries.indices) {
        if (i < 8) {
          entries[i] =
              getColor(
                  0x3F,
                  if ((i and 0x01) != 0) 0xFF else 0x00,
                  if ((i and 0x02) != 0) 0xFF else 0x00,
                  if ((i and 0x04) != 0) 0xFF else 0x00)
        } else {
          when (i and 0x88) {
            0x00 ->
              entries[i] =
                  getColor(
                      0xFF,
                      (if ((i and 0x01) != 0) 0x55 else 0x00) + (if ((i and 0x10) != 0) 0xAA else 0x00),
                      (if ((i and 0x02) != 0) 0x55 else 0x00) + (if ((i and 0x20) != 0) 0xAA else 0x00),
                      (if ((i and 0x04) != 0) 0x55 else 0x00) + (if ((i and 0x40) != 0) 0xAA else 0x00))
            0x08 ->
              entries[i] =
                  getColor(
                      0x7F,
                      (if ((i and 0x01) != 0) 0x55 else 0x00) + (if ((i and 0x10) != 0) 0xAA else 0x00),
                      (if ((i and 0x02) != 0) 0x55 else 0x00) + (if ((i and 0x20) != 0) 0xAA else 0x00),
                      (if ((i and 0x04) != 0) 0x55 else 0x00) + (if ((i and 0x40) != 0) 0xAA else 0x00))
            0x80 ->
              entries[i] =
                  getColor(
                      0xFF,
                      127 + (if ((i and 0x01) != 0) 0x2B else 0x00) + (if ((i and 0x10) != 0) 0x55 else 0x00),
                      127 + (if ((i and 0x02) != 0) 0x2B else 0x00) + (if ((i and 0x20) != 0) 0x55 else 0x00),
                      127 + (if ((i and 0x04) != 0) 0x2B else 0x00) + (if ((i and 0x40) != 0) 0x55 else 0x00))
            0x88 ->
              entries[i] =
                  getColor(
                      0xFF,
                      (if ((i and 0x01) != 0) 0x2B else 0x00) + (if ((i and 0x10) != 0) 0x55 else 0x00),
                      (if ((i and 0x02) != 0) 0x2B else 0x00) + (if ((i and 0x20) != 0) 0x55 else 0x00),
                      (if ((i and 0x04) != 0) 0x2B else 0x00) + (if ((i and 0x40) != 0) 0xAA else 0x00))
          }
        }
      }
      return entries
    }

    private fun getColor(a: Int, r: Int, g: Int, b: Int): Int {
      return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun paintPixelDataSubBlocks(
        objectData: ObjectData,
        clutDefinition: ClutDefinition,
        regionDepth: Int,
        horizontalAddress: Int,
        verticalAddress: Int,
        paint: Paint?,
        canvas: Canvas
    ) {
      val clutEntries = when (regionDepth) {
        REGION_DEPTH_8_BIT -> clutDefinition.clutEntries8Bit
        REGION_DEPTH_4_BIT -> clutDefinition.clutEntries4Bit
        else -> clutDefinition.clutEntries2Bit
      }
      paintPixelDataSubBlock(
          objectData.topFieldData,
          clutEntries,
          regionDepth,
          horizontalAddress,
          verticalAddress,
          paint,
          canvas)
      paintPixelDataSubBlock(
          objectData.bottomFieldData,
          clutEntries,
          regionDepth,
          horizontalAddress,
          verticalAddress + 1,
          paint,
          canvas)
    }

    private fun paintPixelDataSubBlock(
        pixelData: ByteArray,
        clutEntries: IntArray,
        regionDepth: Int,
        horizontalAddress: Int,
        verticalAddress: Int,
        paint: Paint?,
        canvas: Canvas
    ) {
      val data = ParsableBitArray(pixelData)
      var column = horizontalAddress
      var line = verticalAddress
      var clutMapTable2To4: ByteArray? = null
      var clutMapTable2To8: ByteArray? = null
      var clutMapTable4To8: ByteArray? = null

      while (data.bitsLeft() != 0) {
        val dataType = data.readBits(8)
        when (dataType) {
          DATA_TYPE_2BP_CODE_STRING -> {
            val clutMapTable2ToX = when (regionDepth) {
              REGION_DEPTH_8_BIT -> clutMapTable2To8 ?: defaultMap2To8
              REGION_DEPTH_4_BIT -> clutMapTable2To4 ?: defaultMap2To4
              else -> null
            }
            column =
                paint2BitPixelCodeString(
                    data, clutEntries, clutMapTable2ToX, column, line, paint, canvas)
            data.byteAlign()
          }
          DATA_TYPE_4BP_CODE_STRING -> {
            val clutMapTable4ToX = if (regionDepth == REGION_DEPTH_8_BIT) {
              clutMapTable4To8 ?: defaultMap4To8
            } else {
              null
            }
            column =
                paint4BitPixelCodeString(
                    data, clutEntries, clutMapTable4ToX, column, line, paint, canvas)
            data.byteAlign()
          }
          DATA_TYPE_8BP_CODE_STRING -> {
            column =
                paint8BitPixelCodeString(
                    data, clutEntries, null, column, line, paint, canvas)
          }
          DATA_TYPE_24_TABLE_DATA -> clutMapTable2To4 = buildClutMapTable(4, 4, data)
          DATA_TYPE_28_TABLE_DATA -> clutMapTable2To8 = buildClutMapTable(4, 8, data)
          DATA_TYPE_48_TABLE_DATA -> clutMapTable4To8 = buildClutMapTable(16, 8, data)
          DATA_TYPE_END_LINE -> {
            column = horizontalAddress
            line += 2
          }
          else -> {}
        }
      }
    }

    private fun paint2BitPixelCodeString(
        data: ParsableBitArray,
        clutEntries: IntArray,
        clutMapTable: ByteArray?,
        column: Int,
        line: Int,
        paint: Paint?,
        canvas: Canvas
    ): Int {
      var currentColumn = column
      var endOfPixelCodeString = false
      do {
        var runLength = 0
        var clutIndex = 0
        val peek = data.readBits(2)
        if (peek != 0x00) {
          runLength = 1
          clutIndex = peek
        } else if (data.readBit()) {
          runLength = 3 + data.readBits(3)
          clutIndex = data.readBits(2)
        } else if (data.readBit()) {
          runLength = 1
        } else {
          when (data.readBits(2)) {
            0x00 -> endOfPixelCodeString = true
            0x01 -> runLength = 2
            0x02 -> {
              runLength = 12 + data.readBits(4)
              clutIndex = data.readBits(2)
            }
            0x03 -> {
              runLength = 29 + data.readBits(8)
              clutIndex = data.readBits(2)
            }
          }
        }

        if (runLength != 0 && paint != null) {
          paint.color = clutEntries[if (clutMapTable != null) (clutMapTable[clutIndex].toInt() and 0xFF) else clutIndex]
          canvas.drawRect(currentColumn.toFloat(), line.toFloat(), (currentColumn + runLength).toFloat(), (line + 1).toFloat(), paint)
        }

        currentColumn += runLength
      } while (!endOfPixelCodeString)

      return currentColumn
    }

    private fun paint4BitPixelCodeString(
        data: ParsableBitArray,
        clutEntries: IntArray,
        clutMapTable: ByteArray?,
        column: Int,
        line: Int,
        paint: Paint?,
        canvas: Canvas
    ): Int {
      var currentColumn = column
      var endOfPixelCodeString = false
      do {
        var runLength = 0
        var clutIndex = 0
        var peek = data.readBits(4)
        if (peek != 0x00) {
          runLength = 1
          clutIndex = peek
        } else if (!data.readBit()) {
          peek = data.readBits(3)
          if (peek != 0x00) {
            runLength = 2 + peek
            clutIndex = 0x00
          } else {
            endOfPixelCodeString = true
          }
        } else if (!data.readBit()) {
          runLength = 4 + data.readBits(2)
          clutIndex = data.readBits(4)
        } else {
          when (data.readBits(2)) {
            0x00 -> runLength = 1
            0x01 -> runLength = 2
            0x02 -> {
              runLength = 9 + data.readBits(4)
              clutIndex = data.readBits(4)
            }
            0x03 -> {
              runLength = 25 + data.readBits(8)
              clutIndex = data.readBits(4)
            }
          }
        }

        if (runLength != 0 && paint != null) {
          paint.color = clutEntries[if (clutMapTable != null) (clutMapTable[clutIndex].toInt() and 0xFF) else clutIndex]
          canvas.drawRect(currentColumn.toFloat(), line.toFloat(), (currentColumn + runLength).toFloat(), (line + 1).toFloat(), paint)
        }

        currentColumn += runLength
      } while (!endOfPixelCodeString)

      return currentColumn
    }

    private fun paint8BitPixelCodeString(
        data: ParsableBitArray,
        clutEntries: IntArray,
        clutMapTable: ByteArray?,
        column: Int,
        line: Int,
        paint: Paint?,
        canvas: Canvas
    ): Int {
      var currentColumn = column
      var endOfPixelCodeString = false
      do {
        var runLength = 0
        var clutIndex = 0
        val peek = data.readBits(8)
        if (peek != 0x00) {
          runLength = 1
          clutIndex = peek
        } else {
          if (!data.readBit()) {
            val peek7 = data.readBits(7)
            if (peek7 != 0x00) {
              runLength = peek7
              clutIndex = 0x00
            } else {
              endOfPixelCodeString = true
            }
          } else {
            runLength = data.readBits(7)
            clutIndex = data.readBits(8)
          }
        }

        if (runLength != 0 && paint != null) {
          paint.color = clutEntries[if (clutMapTable != null) (clutMapTable[clutIndex].toInt() and 0xFF) else clutIndex]
          canvas.drawRect(currentColumn.toFloat(), line.toFloat(), (currentColumn + runLength).toFloat(), (line + 1).toFloat(), paint)
        }
        currentColumn += runLength
      } while (!endOfPixelCodeString)

      return currentColumn
    }

    private fun buildClutMapTable(length: Int, bitsPerEntry: Int, data: ParsableBitArray): ByteArray {
      val clutMapTable = ByteArray(length)
      for (i in 0 until length) {
        clutMapTable[i] = data.readBits(bitsPerEntry).toByte()
      }
      return clutMapTable
    }
  }

  private class SubtitleService(val subtitlePageId: Int, val ancillaryPageId: Int) {
    val regions: SparseArray<RegionComposition> = SparseArray()
    val cluts: SparseArray<ClutDefinition> = SparseArray()
    val objects: SparseArray<ObjectData> = SparseArray()
    val ancillaryCluts: SparseArray<ClutDefinition> = SparseArray()
    val ancillaryObjects: SparseArray<ObjectData> = SparseArray()

    var displayDefinition: DisplayDefinition? = null
    var pageComposition: PageComposition? = null

    fun reset() {
      regions.clear()
      cluts.clear()
      objects.clear()
      ancillaryCluts.clear()
      ancillaryObjects.clear()
      displayDefinition = null
      pageComposition = null
    }
  }

  private class DisplayDefinition(
      val width: Int,
      val height: Int,
      val horizontalPositionMinimum: Int,
      val horizontalPositionMaximum: Int,
      val verticalPositionMinimum: Int,
      val verticalPositionMaximum: Int
  )

  private class PageComposition(
      val timeOutSecs: Int,
      val version: Int,
      val state: Int,
      val regions: SparseArray<PageRegion>
  )

  private class PageRegion(val horizontalAddress: Int, val verticalAddress: Int)

  private class RegionComposition(
      val id: Int,
      val fillFlag: Boolean,
      val width: Int,
      val height: Int,
      val levelOfCompatibility: Int,
      val depth: Int,
      val clutId: Int,
      val pixelCode8Bit: Int,
      val pixelCode4Bit: Int,
      val pixelCode2Bit: Int,
      val regionObjects: SparseArray<RegionObject>
  ) {
    fun mergeFrom(otherRegionComposition: RegionComposition) {
      val otherRegionObjects = otherRegionComposition.regionObjects
      for (i in 0 until otherRegionObjects.size()) {
        regionObjects.put(otherRegionObjects.keyAt(i), otherRegionObjects.valueAt(i))
      }
    }
  }

  private class RegionObject(
      val type: Int,
      val provider: Int,
      val horizontalPosition: Int,
      val verticalPosition: Int,
      val foregroundPixelCode: Int,
      val backgroundPixelCode: Int
  )

  private class ClutDefinition(
      val id: Int,
      val clutEntries2Bit: IntArray,
      val clutEntries4Bit: IntArray,
      val clutEntries8Bit: IntArray
  )

  private class ObjectData(
      val id: Int,
      val nonModifyingColorFlag: Boolean,
      val topFieldData: ByteArray,
      val bottomFieldData: ByteArray
  )
}
