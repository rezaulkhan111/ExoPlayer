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
package com.google.android.exoplayer2.text.ttml

import android.text.Layout
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.text.Cue
import com.google.android.exoplayer2.text.SimpleSubtitleDecoder
import com.google.android.exoplayer2.text.Subtitle
import com.google.android.exoplayer2.text.SubtitleDecoderException
import com.google.android.exoplayer2.text.span.TextAnnotation
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.ColorParser
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.Util
import com.google.android.exoplayer2.util.XmlPullParserUtil
import com.google.common.base.Ascii
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.ArrayDeque
import java.util.HashMap
import java.util.regex.Matcher
import java.util.regex.Pattern
import kotlin.math.max
import kotlin.math.min
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import org.xmlpull.v1.XmlPullParserFactory

/** A [SimpleSubtitleDecoder] for TTML supporting the DFXP presentation profile. */
class TtmlDecoder : SimpleSubtitleDecoder("TtmlDecoder") {

  private val xmlParserFactory: XmlPullParserFactory

  init {
    try {
      xmlParserFactory = XmlPullParserFactory.newInstance()
      xmlParserFactory.isNamespaceAware = true
    } catch (e: XmlPullParserException) {
      throw RuntimeException("Couldn't create XmlPullParserFactory instance", e)
    }
  }

  @Throws(SubtitleDecoderException::class)
  override fun decode(data: ByteArray, length: Int, reset: Boolean): Subtitle {
    try {
      val xmlParser = xmlParserFactory.newPullParser()
      val globalStyles = HashMap<String, TtmlStyle>()
      val regionMap = HashMap<String, TtmlRegion>()
      val imageMap = HashMap<String, String>()
      regionMap[TtmlNode.ANONYMOUS_REGION_ID] = TtmlRegion(TtmlNode.ANONYMOUS_REGION_ID)
      val inputStream = ByteArrayInputStream(data, 0, length)
      xmlParser.setInput(inputStream, null)
      var ttmlSubtitle: TtmlSubtitle? = null
      val nodeStack = ArrayDeque<TtmlNode>()
      var unsupportedNodeDepth = 0
      var eventType = xmlParser.eventType
      var frameAndTickRate = DEFAULT_FRAME_AND_TICK_RATE
      var cellResolution = DEFAULT_CELL_RESOLUTION
      var ttsExtent: TtsExtent? = null
      while (eventType != XmlPullParser.END_DOCUMENT) {
        val parent = nodeStack.peek()
        if (unsupportedNodeDepth == 0) {
          val name = xmlParser.name
          if (eventType == XmlPullParser.START_TAG) {
            if (TtmlNode.TAG_TT == name) {
              frameAndTickRate = parseFrameAndTickRates(xmlParser)
              cellResolution = parseCellResolution(xmlParser, DEFAULT_CELL_RESOLUTION)
              ttsExtent = parseTtsExtent(xmlParser)
            }
            if (!isSupportedTag(name)) {
              Log.i(TAG, "Ignoring unsupported tag: " + xmlParser.name)
              unsupportedNodeDepth++
            } else if (TtmlNode.TAG_HEAD == name) {
              parseHeader(xmlParser, globalStyles, cellResolution, ttsExtent, regionMap, imageMap)
            } else {
              try {
                val node = parseNode(xmlParser, parent, regionMap, frameAndTickRate)
                nodeStack.push(node)
                parent?.addChild(node)
              } catch (e: SubtitleDecoderException) {
                Log.w(TAG, "Suppressing parser error", e)
                unsupportedNodeDepth++
              }
            }
          } else if (eventType == XmlPullParser.TEXT) {
            checkNotNull(parent)!!.addChild(TtmlNode.buildTextNode(xmlParser.text))
          } else if (eventType == XmlPullParser.END_TAG) {
            if (xmlParser.name == TtmlNode.TAG_TT) {
              ttmlSubtitle =
                  TtmlSubtitle(
                      checkNotNull(nodeStack.peek())!!, globalStyles, regionMap, imageMap)
            }
            nodeStack.pop()
          }
        } else {
          if (eventType == XmlPullParser.START_TAG) {
            unsupportedNodeDepth++
          } else if (eventType == XmlPullParser.END_TAG) {
            unsupportedNodeDepth--
          }
        }
        xmlParser.next()
        eventType = xmlParser.eventType
      }
      if (ttmlSubtitle != null) {
        return ttmlSubtitle
      } else {
        throw SubtitleDecoderException("No TTML subtitles found")
      }
    } catch (xppe: XmlPullParserException) {
      throw SubtitleDecoderException("Unable to decode source", xppe)
    } catch (e: IOException) {
      throw IllegalStateException("Unexpected error when reading input.", e)
    }
  }

  private class FrameAndTickRate(val effectiveFrameRate: Float, val subFrameRate: Int, val tickRate: Int)

  private class CellResolution(val columns: Int, val rows: Int)

  private class TtsExtent(val width: Int, val height: Int)

  companion object {

    private const val TAG = "TtmlDecoder"

    private const val TTP = "http://www.w3.org/ns/ttml#parameter"

    private const val ATTR_BEGIN = "begin"
    private const val ATTR_DURATION = "dur"
    private const val ATTR_END = "end"
    private const val ATTR_STYLE = "style"
    private const val ATTR_REGION = "region"
    private const val ATTR_IMAGE = "backgroundImage"

    private val CLOCK_TIME =
        Pattern.compile(
            "^([0-9][0-9]+):([0-9][0-9]):([0-9][0-9])" +
                "(?:(\\.[0-9]+)|:([0-9][0-9])(?:\\.([0-9]+))?)?$")
    private val OFFSET_TIME =
        Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)(h|m|s|ms|f|t)$")
    private val FONT_SIZE = Pattern.compile("^(([0-9]*.)?[0-9]+)(px|em|%)$")
    val SIGNED_PERCENTAGE = Pattern.compile("^([-+]?\\d+\\.?\\d*?)%$")
    val PERCENTAGE_COORDINATES =
        Pattern.compile("^(\\d+\\.?\\d*?)% (\\d+\\.?\\d*?)%$")
    private val PIXEL_COORDINATES =
        Pattern.compile("^(\\d+\\.?\\d*?)px (\\d+\\.?\\d*?)px$")
    private val CELL_RESOLUTION = Pattern.compile("^(\\d+) (\\d+)$")

    private const val DEFAULT_FRAME_RATE = 30

    private val DEFAULT_FRAME_AND_TICK_RATE =
        FrameAndTickRate(DEFAULT_FRAME_RATE.toFloat(), 1, 1)
    private val DEFAULT_CELL_RESOLUTION =
        CellResolution(/* columns= */ 32, /* rows= */ 15)

    @Throws(SubtitleDecoderException::class)
    private fun parseFrameAndTickRates(xmlParser: XmlPullParser): FrameAndTickRate {
      var frameRate = DEFAULT_FRAME_RATE
      val frameRateString = xmlParser.getAttributeValue(TTP, "frameRate")
      if (frameRateString != null) {
        frameRate = frameRateString.toInt()
      }

      var frameRateMultiplier = 1f
      val frameRateMultiplierString = xmlParser.getAttributeValue(TTP, "frameRateMultiplier")
      if (frameRateMultiplierString != null) {
        val parts = Util.split(frameRateMultiplierString, " ")
        if (parts.size != 2) {
          throw SubtitleDecoderException("frameRateMultiplier doesn't have 2 parts")
        }
        val numerator = parts[0]!!.toFloat()
        val denominator = parts[1]!!.toFloat()
        frameRateMultiplier = numerator / denominator
      }

      var subFrameRate = DEFAULT_FRAME_AND_TICK_RATE.subFrameRate
      val subFrameRateString = xmlParser.getAttributeValue(TTP, "subFrameRate")
      if (subFrameRateString != null) {
        subFrameRate = subFrameRateString.toInt()
      }

      var tickRate = DEFAULT_FRAME_AND_TICK_RATE.tickRate
      val tickRateString = xmlParser.getAttributeValue(TTP, "tickRate")
      if (tickRateString != null) {
        tickRate = tickRateString.toInt()
      }
      return FrameAndTickRate(frameRate * frameRateMultiplier, subFrameRate, tickRate)
    }

    @Throws(SubtitleDecoderException::class)
    private fun parseCellResolution(
        xmlParser: XmlPullParser, defaultValue: CellResolution
    ): CellResolution {
      val cellResolution = xmlParser.getAttributeValue(TTP, "cellResolution")
          ?: return defaultValue

      val cellResolutionMatcher = CELL_RESOLUTION.matcher(cellResolution)
      if (!cellResolutionMatcher.matches()) {
        Log.w(TAG, "Ignoring malformed cell resolution: $cellResolution")
        return defaultValue
      }
      return try {
        val columns = checkNotNull(cellResolutionMatcher.group(1))!!.toInt()
        val rows = checkNotNull(cellResolutionMatcher.group(2))!!.toInt()
        if (columns == 0 || rows == 0) {
          throw SubtitleDecoderException("Invalid cell resolution $columns $rows")
        }
        CellResolution(columns, rows)
      } catch (e: NumberFormatException) {
        Log.w(TAG, "Ignoring malformed cell resolution: $cellResolution")
        defaultValue
      }
    }

    private fun parseTtsExtent(xmlParser: XmlPullParser): TtsExtent? {
      val ttsExtent = XmlPullParserUtil.getAttributeValue(xmlParser, TtmlNode.ATTR_TTS_EXTENT)
          ?: return null

      val extentMatcher = PIXEL_COORDINATES.matcher(ttsExtent)
      if (!extentMatcher.matches()) {
        Log.w(TAG, "Ignoring non-pixel tts extent: $ttsExtent")
        return null
      }
      return try {
        val width = checkNotNull(extentMatcher.group(1))!!.toInt()
        val height = checkNotNull(extentMatcher.group(2))!!.toInt()
        TtsExtent(width, height)
      } catch (e: NumberFormatException) {
        Log.w(TAG, "Ignoring malformed tts extent: $ttsExtent")
        null
      }
    }

    @Throws(IOException::class, XmlPullParserException::class)
    private fun parseHeader(
        xmlParser: XmlPullParser,
        globalStyles: MutableMap<String, TtmlStyle>,
        cellResolution: CellResolution,
        ttsExtent: TtsExtent?,
        globalRegions: MutableMap<String, TtmlRegion>,
        imageMap: MutableMap<String, String>
    ): Map<String, TtmlStyle> {
      do {
        xmlParser.next()
        if (XmlPullParserUtil.isStartTag(xmlParser, TtmlNode.TAG_STYLE)) {
          val parentStyleId = XmlPullParserUtil.getAttributeValue(xmlParser, ATTR_STYLE)
          val style = parseStyleAttributes(xmlParser, TtmlStyle())
          if (parentStyleId != null) {
            for (id in parseStyleIds(parentStyleId)) {
              style.chain(globalStyles[id])
            }
          }
          val styleId = style.id
          if (styleId != null) {
            globalStyles[styleId] = style
          }
        } else if (XmlPullParserUtil.isStartTag(xmlParser, TtmlNode.TAG_REGION)) {
          val ttmlRegion = parseRegionAttributes(xmlParser, cellResolution, ttsExtent)
          if (ttmlRegion != null) {
            globalRegions[ttmlRegion.id] = ttmlRegion
          }
        } else if (XmlPullParserUtil.isStartTag(xmlParser, TtmlNode.TAG_METADATA)) {
          parseMetadata(xmlParser, imageMap)
        }
      } while (!XmlPullParserUtil.isEndTag(xmlParser, TtmlNode.TAG_HEAD))
      return globalStyles
    }

    @Throws(IOException::class, XmlPullParserException::class)
    private fun parseMetadata(xmlParser: XmlPullParser, imageMap: MutableMap<String, String>) {
      do {
        xmlParser.next()
        if (XmlPullParserUtil.isStartTag(xmlParser, TtmlNode.TAG_IMAGE)) {
          val id = XmlPullParserUtil.getAttributeValue(xmlParser, "id")
          if (id != null) {
            val encodedBitmapData = xmlParser.nextText()
            imageMap[id] = encodedBitmapData
          }
        }
      } while (!XmlPullParserUtil.isEndTag(xmlParser, TtmlNode.TAG_METADATA))
    }

    private fun parseRegionAttributes(
        xmlParser: XmlPullParser, cellResolution: CellResolution, ttsExtent: TtsExtent?
    ): TtmlRegion? {
      val regionId = XmlPullParserUtil.getAttributeValue(xmlParser, TtmlNode.ATTR_ID)
          ?: return null

      var position: Float
      var line: Float

      val regionOrigin = XmlPullParserUtil.getAttributeValue(xmlParser, TtmlNode.ATTR_TTS_ORIGIN)
      if (regionOrigin != null) {
        val originPercentageMatcher = PERCENTAGE_COORDINATES.matcher(regionOrigin)
        val originPixelMatcher = PIXEL_COORDINATES.matcher(regionOrigin)
        if (originPercentageMatcher.matches()) {
          try {
            position = checkNotNull(originPercentageMatcher.group(1))!!.toFloat() / 100f
            line = checkNotNull(originPercentageMatcher.group(2))!!.toFloat() / 100f
          } catch (e: NumberFormatException) {
            Log.w(TAG, "Ignoring region with malformed origin: $regionOrigin")
            return null
          }
        } else if (originPixelMatcher.matches()) {
          if (ttsExtent == null) {
            Log.w(TAG, "Ignoring region with missing tts:extent: $regionOrigin")
            return null
          }
          try {
            val width = checkNotNull(originPixelMatcher.group(1))!!.toInt()
            val height = checkNotNull(originPixelMatcher.group(2))!!.toInt()
            position = width / ttsExtent.width.toFloat()
            line = height / ttsExtent.height.toFloat()
          } catch (e: NumberFormatException) {
            Log.w(TAG, "Ignoring region with malformed origin: $regionOrigin")
            return null
          }
        } else {
          Log.w(TAG, "Ignoring region with unsupported origin: $regionOrigin")
          return null
        }
      } else {
        Log.w(TAG, "Ignoring region without an origin")
        return null
      }

      val width: Float
      val height: Float
      val regionExtent = XmlPullParserUtil.getAttributeValue(xmlParser, TtmlNode.ATTR_TTS_EXTENT)
      if (regionExtent != null) {
        val extentPercentageMatcher = PERCENTAGE_COORDINATES.matcher(regionExtent)
        val extentPixelMatcher = PIXEL_COORDINATES.matcher(regionExtent)
        if (extentPercentageMatcher.matches()) {
          try {
            width = checkNotNull(extentPercentageMatcher.group(1))!!.toFloat() / 100f
            height = checkNotNull(extentPercentageMatcher.group(2))!!.toFloat() / 100f
          } catch (e: NumberFormatException) {
            Log.w(TAG, "Ignoring region with malformed extent: $regionOrigin")
            return null
          }
        } else if (extentPixelMatcher.matches()) {
          if (ttsExtent == null) {
            Log.w(TAG, "Ignoring region with missing tts:extent: $regionOrigin")
            return null
          }
          try {
            val extentWidth = checkNotNull(extentPixelMatcher.group(1))!!.toInt()
            val extentHeight = checkNotNull(extentPixelMatcher.group(2))!!.toInt()
            width = extentWidth / ttsExtent.width.toFloat()
            height = extentHeight / ttsExtent.height.toFloat()
          } catch (e: NumberFormatException) {
            Log.w(TAG, "Ignoring region with malformed extent: $regionOrigin")
            return null
          }
        } else {
          Log.w(TAG, "Ignoring region with unsupported extent: $regionOrigin")
          return null
        }
      } else {
        Log.w(TAG, "Ignoring region without an extent")
        return null
      }

      var lineAnchor = Cue.ANCHOR_TYPE_START
      val displayAlign =
          XmlPullParserUtil.getAttributeValue(xmlParser, TtmlNode.ATTR_TTS_DISPLAY_ALIGN)
      if (displayAlign != null) {
        when (Ascii.toLowerCase(displayAlign)) {
          "center" -> {
            lineAnchor = Cue.ANCHOR_TYPE_MIDDLE
            line += height / 2
          }
          "after" -> {
            lineAnchor = Cue.ANCHOR_TYPE_END
            line += height
          }
          else -> {}
        }
      }

      val regionTextHeight = 1.0f / cellResolution.rows

      var verticalType = Cue.TYPE_UNSET
      val writingDirection =
          XmlPullParserUtil.getAttributeValue(xmlParser, TtmlNode.ATTR_TTS_WRITING_MODE)
      if (writingDirection != null) {
        when (Ascii.toLowerCase(writingDirection)) {
          TtmlNode.VERTICAL, TtmlNode.VERTICAL_LR -> verticalType = Cue.VERTICAL_TYPE_LR
          TtmlNode.VERTICAL_RL -> verticalType = Cue.VERTICAL_TYPE_RL
          else -> {}
        }
      }
      return TtmlRegion(
          regionId,
          position,
          line,
          /* lineType= */ Cue.LINE_TYPE_FRACTION,
          lineAnchor,
          width,
          height,
          /* textSizeType= */ Cue.TEXT_SIZE_TYPE_FRACTIONAL_IGNORE_PADDING,
          /* textSize= */ regionTextHeight,
          verticalType)
    }

    private fun parseStyleIds(parentStyleIds: String): Array<String> {
      val trimmed = parentStyleIds.trim()
      return if (trimmed.isEmpty()) arrayOf() else Util.split(trimmed, "\\s+").filterNotNull().toTypedArray()
    }

    private fun parseStyleAttributes(parser: XmlPullParser, style: TtmlStyle?): TtmlStyle {
      var currentStyle = style
      val attributeCount = parser.attributeCount
      for (i in 0 until attributeCount) {
        val attributeValue = parser.getAttributeValue(i)
        when (parser.getAttributeName(i)) {
          TtmlNode.ATTR_ID -> {
            if (TtmlNode.TAG_STYLE == parser.name) {
              currentStyle = createIfNull(currentStyle).setId(attributeValue)
            }
          }
          TtmlNode.ATTR_TTS_BACKGROUND_COLOR -> {
            currentStyle = createIfNull(currentStyle)
            try {
              currentStyle.setBackgroundColor(ColorParser.parseTtmlColor(attributeValue))
            } catch (e: IllegalArgumentException) {
              Log.w(TAG, "Failed parsing background value: $attributeValue")
            }
          }
          TtmlNode.ATTR_TTS_COLOR -> {
            currentStyle = createIfNull(currentStyle)
            try {
              currentStyle.setFontColor(ColorParser.parseTtmlColor(attributeValue))
            } catch (e: IllegalArgumentException) {
              Log.w(TAG, "Failed parsing color value: $attributeValue")
            }
          }
          TtmlNode.ATTR_TTS_FONT_FAMILY -> {
            currentStyle = createIfNull(currentStyle).setFontFamily(attributeValue)
          }
          TtmlNode.ATTR_TTS_FONT_SIZE -> {
            try {
              currentStyle = createIfNull(currentStyle)
              parseFontSize(attributeValue, currentStyle)
            } catch (e: SubtitleDecoderException) {
              Log.w(TAG, "Failed parsing fontSize value: $attributeValue")
            }
          }
          TtmlNode.ATTR_TTS_FONT_WEIGHT -> {
            currentStyle = createIfNull(currentStyle).setBold(TtmlNode.BOLD.equals(attributeValue, ignoreCase = true))
          }
          TtmlNode.ATTR_TTS_FONT_STYLE -> {
            currentStyle = createIfNull(currentStyle).setItalic(TtmlNode.ITALIC.equals(attributeValue, ignoreCase = true))
          }
          TtmlNode.ATTR_TTS_TEXT_ALIGN -> {
            currentStyle = createIfNull(currentStyle).setTextAlign(parseAlignment(attributeValue))
          }
          TtmlNode.ATTR_EBUTTS_MULTI_ROW_ALIGN -> {
            currentStyle = createIfNull(currentStyle).setMultiRowAlign(parseAlignment(attributeValue))
          }
          TtmlNode.ATTR_TTS_TEXT_COMBINE -> {
            when (Ascii.toLowerCase(attributeValue)) {
              TtmlNode.COMBINE_NONE -> currentStyle = createIfNull(currentStyle).setTextCombine(false)
              TtmlNode.COMBINE_ALL -> currentStyle = createIfNull(currentStyle).setTextCombine(true)
              else -> {}
            }
          }
          TtmlNode.ATTR_TTS_RUBY -> {
            when (Ascii.toLowerCase(attributeValue)) {
              TtmlNode.RUBY_CONTAINER -> currentStyle = createIfNull(currentStyle).setRubyType(TtmlStyle.RUBY_TYPE_CONTAINER)
              TtmlNode.RUBY_BASE, TtmlNode.RUBY_BASE_CONTAINER -> currentStyle = createIfNull(currentStyle).setRubyType(TtmlStyle.RUBY_TYPE_BASE)
              TtmlNode.RUBY_TEXT, TtmlNode.RUBY_TEXT_CONTAINER -> currentStyle = createIfNull(currentStyle).setRubyType(TtmlStyle.RUBY_TYPE_TEXT)
              TtmlNode.RUBY_DELIMITER -> currentStyle = createIfNull(currentStyle).setRubyType(TtmlStyle.RUBY_TYPE_DELIMITER)
              else -> {}
            }
          }
          TtmlNode.ATTR_TTS_RUBY_POSITION -> {
            when (Ascii.toLowerCase(attributeValue)) {
              TtmlNode.ANNOTATION_POSITION_BEFORE -> currentStyle = createIfNull(currentStyle).setRubyPosition(TextAnnotation.POSITION_BEFORE)
              TtmlNode.ANNOTATION_POSITION_AFTER -> currentStyle = createIfNull(currentStyle).setRubyPosition(TextAnnotation.POSITION_AFTER)
              else -> {}
            }
          }
          TtmlNode.ATTR_TTS_TEXT_DECORATION -> {
            when (Ascii.toLowerCase(attributeValue)) {
              TtmlNode.LINETHROUGH -> currentStyle = createIfNull(currentStyle).setLinethrough(true)
              TtmlNode.NO_LINETHROUGH -> currentStyle = createIfNull(currentStyle).setLinethrough(false)
              TtmlNode.UNDERLINE -> currentStyle = createIfNull(currentStyle).setUnderline(true)
              TtmlNode.NO_UNDERLINE -> currentStyle = createIfNull(currentStyle).setUnderline(false)
            }
          }
          TtmlNode.ATTR_TTS_TEXT_EMPHASIS -> {
            currentStyle = createIfNull(currentStyle).setTextEmphasis(TextEmphasis.parse(attributeValue))
          }
          TtmlNode.ATTR_TTS_SHEAR -> {
            currentStyle = createIfNull(currentStyle).setShearPercentage(parseShear(attributeValue))
          }
          else -> {}
        }
      }
      return currentStyle!!
    }

    private fun createIfNull(style: TtmlStyle?): TtmlStyle {
      return style ?: TtmlStyle()
    }

    private fun parseAlignment(alignment: String): Layout.Alignment? {
      return when (Ascii.toLowerCase(alignment)) {
        TtmlNode.LEFT, TtmlNode.START -> Layout.Alignment.ALIGN_NORMAL
        TtmlNode.RIGHT, TtmlNode.END -> Layout.Alignment.ALIGN_OPPOSITE
        TtmlNode.CENTER -> Layout.Alignment.ALIGN_CENTER
        else -> null
      }
    }

    @Throws(SubtitleDecoderException::class)
    private fun parseNode(
        parser: XmlPullParser,
        parent: TtmlNode?,
        regionMap: Map<String, TtmlRegion>,
        frameAndTickRate: FrameAndTickRate
    ): TtmlNode {
      var duration = C.TIME_UNSET
      var startTime = C.TIME_UNSET
      var endTime = C.TIME_UNSET
      var regionId = TtmlNode.ANONYMOUS_REGION_ID
      var imageId: String? = null
      var styleIds: Array<String>? = null
      val attributeCount = parser.attributeCount
      val style = parseStyleAttributes(parser, null)
      for (i in 0 until attributeCount) {
        val attr = parser.getAttributeName(i)
        val value = parser.getAttributeValue(i)
        when (attr) {
          ATTR_BEGIN -> startTime = parseTimeExpression(value, frameAndTickRate)
          ATTR_END -> endTime = parseTimeExpression(value, frameAndTickRate)
          ATTR_DURATION -> duration = parseTimeExpression(value, frameAndTickRate)
          ATTR_STYLE -> {
            val ids = parseStyleIds(value)
            if (ids.isNotEmpty()) {
              styleIds = ids
            }
          }
          ATTR_REGION -> {
            if (regionMap.containsKey(value)) {
              regionId = value
            }
          }
          ATTR_IMAGE -> {
            if (value.startsWith("#")) {
              imageId = value.substring(1)
            }
          }
          else -> {}
        }
      }
      if (parent != null && parent.startTimeUs != C.TIME_UNSET) {
        if (startTime != C.TIME_UNSET) {
          startTime += parent.startTimeUs
        }
        if (endTime != C.TIME_UNSET) {
          endTime += parent.startTimeUs
        }
      }
      if (endTime == C.TIME_UNSET) {
        if (duration != C.TIME_UNSET) {
          endTime = startTime + duration
        } else if (parent != null && parent.endTimeUs != C.TIME_UNSET) {
          endTime = parent.endTimeUs
        }
      }

      return TtmlNode.buildNode(
          parser.name, startTime, endTime, style, styleIds, regionId, imageId, parent)
    }

    private fun isSupportedTag(tag: String): Boolean {
      return tag == TtmlNode.TAG_TT ||
          tag == TtmlNode.TAG_HEAD ||
          tag == TtmlNode.TAG_BODY ||
          tag == TtmlNode.TAG_DIV ||
          tag == TtmlNode.TAG_P ||
          tag == TtmlNode.TAG_SPAN ||
          tag == TtmlNode.TAG_BR ||
          tag == TtmlNode.TAG_STYLE ||
          tag == TtmlNode.TAG_STYLING ||
          tag == TtmlNode.TAG_LAYOUT ||
          tag == TtmlNode.TAG_REGION ||
          tag == TtmlNode.TAG_METADATA ||
          tag == TtmlNode.TAG_IMAGE ||
          tag == TtmlNode.TAG_DATA ||
          tag == TtmlNode.TAG_INFORMATION
    }

    @Throws(SubtitleDecoderException::class)
    private fun parseFontSize(expression: String, out: TtmlStyle) {
      val expressions = Util.split(expression, "\\s+")
      val matcher: Matcher = when (expressions.size) {
        1 -> FONT_SIZE.matcher(expression)
        2 -> {
          Log.w(
              TAG,
              "Multiple values in fontSize attribute. Picking the second value for vertical font size and ignoring the first.")
          FONT_SIZE.matcher(expressions[1]!!)
        }
        else -> throw SubtitleDecoderException(
            "Invalid number of entries for fontSize: " + expressions.size + ".")
      }

      if (matcher.matches()) {
        val unit = checkNotNull(matcher.group(3))!!
        when (unit) {
          "px" -> out.setFontSizeUnit(TtmlStyle.FONT_SIZE_UNIT_PIXEL)
          "em" -> out.setFontSizeUnit(TtmlStyle.FONT_SIZE_UNIT_EM)
          "%" -> out.setFontSizeUnit(TtmlStyle.FONT_SIZE_UNIT_PERCENT)
          else -> throw SubtitleDecoderException("Invalid unit for fontSize: '$unit'.")
        }
        out.setFontSize(checkNotNull(matcher.group(1))!!.toFloat())
      } else {
        throw SubtitleDecoderException("Invalid expression for fontSize: '$expression'.")
      }
    }

    private fun parseShear(expression: String): Float {
      val matcher = SIGNED_PERCENTAGE.matcher(expression)
      if (!matcher.matches()) {
        Log.w(TAG, "Invalid value for shear: $expression")
        return TtmlStyle.UNSPECIFIED_SHEAR
      }
      return try {
        val percentage = checkNotNull(matcher.group(1))!!
        var value = percentage.toFloat()
        value = max(-100f, value)
        value = min(100f, value)
        value
      } catch (e: NumberFormatException) {
        Log.w(TAG, "Failed to parse shear: $expression", e)
        TtmlStyle.UNSPECIFIED_SHEAR
      }
    }

    @Throws(SubtitleDecoderException::class)
    private fun parseTimeExpression(time: String, frameAndTickRate: FrameAndTickRate): Long {
      var matcher = CLOCK_TIME.matcher(time)
      if (matcher.matches()) {
        val hours = checkNotNull(matcher.group(1))!!
        var durationSeconds = hours.toLong() * 3600.0
        val minutes = checkNotNull(matcher.group(2))!!
        durationSeconds += minutes.toLong() * 60.0
        val seconds = checkNotNull(matcher.group(3))!!
        durationSeconds += seconds.toLong().toDouble()
        val fraction = matcher.group(4)
        durationSeconds += fraction?.toDouble() ?: 0.0
        val frames = matcher.group(5)
        durationSeconds += if (frames != null) frames.toLong() / frameAndTickRate.effectiveFrameRate.toDouble() else 0.0
        val subframes = matcher.group(6)
        durationSeconds += if (subframes != null) subframes.toLong().toDouble() / frameAndTickRate.subFrameRate / frameAndTickRate.effectiveFrameRate else 0.0
        return (durationSeconds * C.MICROS_PER_SECOND).toLong()
      }
      matcher = OFFSET_TIME.matcher(time)
      if (matcher.matches()) {
        val timeValue = checkNotNull(matcher.group(1))!!
        var offsetSeconds = timeValue.toDouble()
        val unit = checkNotNull(matcher.group(2))!!
        when (unit) {
          "h" -> offsetSeconds *= 3600.0
          "m" -> offsetSeconds *= 60.0
          "s" -> {}
          "ms" -> offsetSeconds /= 1000.0
          "f" -> offsetSeconds /= frameAndTickRate.effectiveFrameRate.toDouble()
          "t" -> offsetSeconds /= frameAndTickRate.tickRate.toDouble()
        }
        return (offsetSeconds * C.MICROS_PER_SECOND).toLong()
      }
      throw SubtitleDecoderException("Malformed time expression: $time")
    }
  }
}
