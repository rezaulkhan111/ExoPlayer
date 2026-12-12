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

import android.graphics.BitmapFactory
import android.text.SpannableStringBuilder
import android.util.Base64
import android.util.Pair
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.text.Cue
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import java.util.ArrayList
import java.util.HashMap
import java.util.TreeMap
import java.util.TreeSet

/** A package internal representation of TTML node. */
internal class TtmlNode private constructor(
    @JvmField val tag: String?,
    @JvmField val text: String?,
    @JvmField val startTimeUs: Long,
    @JvmField val endTimeUs: Long,
    @JvmField val style: TtmlStyle?,
    private val styleIds: Array<String>?,
    @JvmField val regionId: String,
    @JvmField val imageId: String?,
    @JvmField val parent: TtmlNode?
) {

  @JvmField val isTextNode: Boolean = text != null
  private val nodeStartsByRegion: HashMap<String, Int> = HashMap()
  private val nodeEndsByRegion: HashMap<String, Int> = HashMap()

  private var children: MutableList<TtmlNode>? = null

  fun isActive(timeUs: Long): Boolean {
    return (startTimeUs == C.TIME_UNSET && endTimeUs == C.TIME_UNSET) ||
        (startTimeUs <= timeUs && endTimeUs == C.TIME_UNSET) ||
        (startTimeUs == C.TIME_UNSET && timeUs < endTimeUs) ||
        (startTimeUs <= timeUs && timeUs < endTimeUs)
  }

  fun addChild(child: TtmlNode) {
    if (children == null) {
      children = ArrayList()
    }
    children!!.add(child)
  }

  fun getChild(index: Int): TtmlNode {
    val currentChildren = children ?: throw IndexOutOfBoundsException()
    return currentChildren[index]
  }

  val childCount: Int
    get() = children?.size ?: 0

  fun getEventTimesUs(): LongArray {
    val eventTimeSet = TreeSet<Long>()
    getEventTimes(eventTimeSet, false)
    val eventTimes = LongArray(eventTimeSet.size)
    var i = 0
    for (eventTimeUs in eventTimeSet) {
      eventTimes[i++] = eventTimeUs
    }
    return eventTimes
  }

  private fun getEventTimes(out: TreeSet<Long>, descendsPNode: Boolean) {
    val isPNode = TAG_P == tag
    val isDivNode = TAG_DIV == tag
    if (descendsPNode || isPNode || (isDivNode && imageId != null)) {
      if (startTimeUs != C.TIME_UNSET) {
        out.add(startTimeUs)
      }
      if (endTimeUs != C.TIME_UNSET) {
        out.add(endTimeUs)
      }
    }
    val currentChildren = children ?: return
    for (i in currentChildren.indices) {
      currentChildren[i].getEventTimes(out, descendsPNode || isPNode)
    }
  }

  fun getStyleIds(): Array<String>? {
    return styleIds
  }

  fun getCues(
      timeUs: Long,
      globalStyles: Map<String, TtmlStyle>,
      regionMap: Map<String, TtmlRegion>,
      imageMap: Map<String, String>
  ): List<Cue> {

    val regionImageOutputs = ArrayList<Pair<String, String>>()
    traverseForImage(timeUs, regionId, regionImageOutputs)

    val regionTextOutputs = TreeMap<String, Cue.Builder>()
    traverseForText(timeUs, false, regionId, regionTextOutputs)
    traverseForStyle(timeUs, globalStyles, regionMap, regionId, regionTextOutputs)

    val cues = ArrayList<Cue>()

    for (regionImagePair in regionImageOutputs) {
      val encodedBitmapData = imageMap[regionImagePair.second] ?: continue

      val bitmapData = Base64.decode(encodedBitmapData, Base64.DEFAULT)
      val bitmap = BitmapFactory.decodeByteArray(bitmapData, 0, bitmapData.size)
      val region = checkNotNull(regionMap[regionImagePair.first])!!

      cues.add(
          Cue.Builder()
              .setBitmap(bitmap)
              .setPosition(region.position)
              .setPositionAnchor(Cue.ANCHOR_TYPE_START)
              .setLine(region.line, Cue.LINE_TYPE_FRACTION)
              .setLineAnchor(region.lineAnchor)
              .setSize(region.width)
              .setBitmapHeight(region.height)
              .setVerticalType(region.verticalType)
              .build())
    }

    for ((key, regionOutput) in regionTextOutputs) {
      val region = checkNotNull(regionMap[key])!!
      cleanUpText(checkNotNull(regionOutput.text) as SpannableStringBuilder)
      regionOutput.setLine(region.line, region.lineType)
      regionOutput.setLineAnchor(region.lineAnchor)
      regionOutput.setPosition(region.position)
      regionOutput.setSize(region.width)
      regionOutput.setTextSize(region.textSize, region.textSizeType)
      regionOutput.setVerticalType(region.verticalType)
      cues.add(regionOutput.build())
    }

    return cues
  }

  private fun traverseForImage(
      timeUs: Long, inheritedRegion: String, regionImageList: MutableList<Pair<String, String>>
  ) {
    val resolvedRegionId = if (ANONYMOUS_REGION_ID == regionId) inheritedRegion else regionId
    if (isActive(timeUs) && TAG_DIV == tag && imageId != null) {
      regionImageList.add(Pair(resolvedRegionId, imageId))
      return
    }
    for (i in 0 until childCount) {
      getChild(i).traverseForImage(timeUs, resolvedRegionId, regionImageList)
    }
  }

  private fun traverseForText(
      timeUs: Long,
      descendsPNode: Boolean,
      inheritedRegion: String,
      regionOutputs: MutableMap<String, Cue.Builder>
  ) {
    nodeStartsByRegion.clear()
    nodeEndsByRegion.clear()
    if (TAG_METADATA == tag) {
      return
    }

    val resolvedRegionId = if (ANONYMOUS_REGION_ID == regionId) inheritedRegion else regionId

    if (isTextNode && descendsPNode) {
      getRegionOutputText(resolvedRegionId, regionOutputs).append(checkNotNull(text))
    } else if (TAG_BR == tag && descendsPNode) {
      getRegionOutputText(resolvedRegionId, regionOutputs).append('\n')
    } else if (isActive(timeUs)) {
      for ((key, value) in regionOutputs) {
        nodeStartsByRegion[key] = checkNotNull(value.text)!!.length
      }

      val isPNode = TAG_P == tag
      for (i in 0 until childCount) {
        getChild(i)
            .traverseForText(timeUs, descendsPNode || isPNode, resolvedRegionId, regionOutputs)
      }
      if (isPNode) {
        TtmlRenderUtil.endParagraph(getRegionOutputText(resolvedRegionId, regionOutputs))
      }

      for ((key, value) in regionOutputs) {
        nodeEndsByRegion[key] = checkNotNull(value.text)!!.length
      }
    }
  }

  private fun traverseForStyle(
      timeUs: Long,
      globalStyles: Map<String, TtmlStyle>,
      regionMaps: Map<String, TtmlRegion>,
      inheritedRegion: String,
      regionOutputs: MutableMap<String, Cue.Builder>
  ) {
    if (!isActive(timeUs)) {
      return
    }
    val resolvedRegionId = if (ANONYMOUS_REGION_ID == regionId) inheritedRegion else regionId
    for ((regionId, end) in nodeEndsByRegion) {
      val start = if (nodeStartsByRegion.containsKey(regionId)) nodeStartsByRegion[regionId]!! else 0
      if (start != end) {
        val regionOutput = checkNotNull(regionOutputs[regionId])!!
        val verticalType = checkNotNull(regionMaps[resolvedRegionId])!!.verticalType
        applyStyleToOutput(globalStyles, regionOutput, start, end, verticalType)
      }
    }
    for (i in 0 until childCount) {
      getChild(i)
          .traverseForStyle(timeUs, globalStyles, regionMaps, resolvedRegionId, regionOutputs)
    }
  }

  private fun applyStyleToOutput(
      globalStyles: Map<String, TtmlStyle>,
      regionOutput: Cue.Builder,
      start: Int,
      end: Int,
      verticalType: Int
  ) {
    val resolvedStyle = TtmlRenderUtil.resolveStyle(style, styleIds, globalStyles)
    var text = regionOutput.text as SpannableStringBuilder?
    if (text == null) {
      text = SpannableStringBuilder()
      regionOutput.setText(text)
    }
    if (resolvedStyle != null) {
      TtmlRenderUtil.applyStylesToSpan(
          text, start, end, resolvedStyle, parent, globalStyles, verticalType)
      if (TAG_P == tag) {
        if (resolvedStyle.shearPercentage != TtmlStyle.UNSPECIFIED_SHEAR) {
          regionOutput.setShearDegrees((resolvedStyle.shearPercentage * -90) / 100)
        }
        if (resolvedStyle.textAlign != null) {
          regionOutput.setTextAlignment(resolvedStyle.textAlign)
        }
        if (resolvedStyle.multiRowAlign != null) {
          regionOutput.setMultiRowAlignment(resolvedStyle.multiRowAlign)
        }
      }
    }
  }

  companion object {

    const val TAG_TT = "tt"
    const val TAG_HEAD = "head"
    const val TAG_BODY = "body"
    const val TAG_DIV = "div"
    const val TAG_P = "p"
    const val TAG_SPAN = "span"
    const val TAG_BR = "br"
    const val TAG_STYLE = "style"
    const val TAG_STYLING = "styling"
    const val TAG_LAYOUT = "layout"
    const val TAG_REGION = "region"
    const val TAG_METADATA = "metadata"
    const val TAG_IMAGE = "image"
    const val TAG_DATA = "data"
    const val TAG_INFORMATION = "information"

    const val ANONYMOUS_REGION_ID = ""
    const val ATTR_ID = "id"
    const val ATTR_TTS_ORIGIN = "origin"
    const val ATTR_TTS_EXTENT = "extent"
    const val ATTR_TTS_DISPLAY_ALIGN = "displayAlign"
    const val ATTR_TTS_BACKGROUND_COLOR = "backgroundColor"
    const val ATTR_TTS_FONT_STYLE = "fontStyle"
    const val ATTR_TTS_FONT_SIZE = "fontSize"
    const val ATTR_TTS_FONT_FAMILY = "fontFamily"
    const val ATTR_TTS_FONT_WEIGHT = "fontWeight"
    const val ATTR_TTS_COLOR = "color"
    const val ATTR_TTS_RUBY = "ruby"
    const val ATTR_TTS_RUBY_POSITION = "rubyPosition"
    const val ATTR_TTS_TEXT_DECORATION = "textDecoration"
    const val ATTR_TTS_TEXT_ALIGN = "textAlign"
    const val ATTR_TTS_TEXT_COMBINE = "textCombine"
    const val ATTR_TTS_TEXT_EMPHASIS = "textEmphasis"
    const val ATTR_TTS_WRITING_MODE = "writingMode"
    const val ATTR_TTS_SHEAR = "shear"
    const val ATTR_EBUTTS_MULTI_ROW_ALIGN = "multiRowAlign"

    const val RUBY_CONTAINER = "container"
    const val RUBY_BASE = "base"
    const val RUBY_BASE_CONTAINER = "baseContainer"
    const val RUBY_TEXT = "text"
    const val RUBY_TEXT_CONTAINER = "textContainer"
    const val RUBY_DELIMITER = "delimiter"

    const val ANNOTATION_POSITION_BEFORE = "before"
    const val ANNOTATION_POSITION_AFTER = "after"
    const val ANNOTATION_POSITION_OUTSIDE = "outside"

    const val LINETHROUGH = "linethrough"
    const val NO_LINETHROUGH = "nolinethrough"
    const val UNDERLINE = "underline"
    const val NO_UNDERLINE = "nounderline"
    const val ITALIC = "italic"
    const val BOLD = "bold"

    const val LEFT = "left"
    const val CENTER = "center"
    const val RIGHT = "right"
    const val START = "start"
    const val END = "end"

    const val COMBINE_NONE = "none"
    const val COMBINE_ALL = "all"

    const val VERTICAL = "tb"
    const val VERTICAL_LR = "tblr"
    const val VERTICAL_RL = "tbrl"

    const val TEXT_EMPHASIS_NONE = "none"
    const val TEXT_EMPHASIS_AUTO = "auto"
    const val TEXT_EMPHASIS_MARK_DOT = "dot"
    const val TEXT_EMPHASIS_MARK_SESAME = "sesame"
    const val TEXT_EMPHASIS_MARK_CIRCLE = "circle"
    const val TEXT_EMPHASIS_MARK_FILLED = "filled"
    const val TEXT_EMPHASIS_MARK_OPEN = "open"

    @JvmStatic
    fun buildTextNode(text: String): TtmlNode {
      return TtmlNode(
          /* tag= */ null,
          TtmlRenderUtil.applyTextElementSpacePolicy(text),
          /* startTimeUs= */ C.TIME_UNSET,
          /* endTimeUs= */ C.TIME_UNSET,
          /* style= */ null,
          /* styleIds= */ null,
          ANONYMOUS_REGION_ID,
          /* imageId= */ null,
          /* parent= */ null)
    }

    @JvmStatic
    fun buildNode(
        tag: String?,
        startTimeUs: Long,
        endTimeUs: Long,
        style: TtmlStyle?,
        styleIds: Array<String>?,
        regionId: String,
        imageId: String?,
        parent: TtmlNode?
    ): TtmlNode {
      return TtmlNode(
          tag, /* text= */ null, startTimeUs, endTimeUs, style, styleIds, regionId, imageId, parent)
    }

    private fun getRegionOutputText(
        resolvedRegionId: String, regionOutputs: MutableMap<String, Cue.Builder>
    ): SpannableStringBuilder {
      if (!regionOutputs.containsKey(resolvedRegionId)) {
        val regionOutput = Cue.Builder()
        regionOutput.setText(SpannableStringBuilder())
        regionOutputs[resolvedRegionId] = regionOutput
      }
      return checkNotNull(regionOutputs[resolvedRegionId]!!.text) as SpannableStringBuilder
    }

    private fun cleanUpText(builder: SpannableStringBuilder) {
      val deleteTextSpans = builder.getSpans(0, builder.length, DeleteTextSpan::class.java)
      for (deleteTextSpan in deleteTextSpans) {
        builder.replace(builder.getSpanStart(deleteTextSpan), builder.getSpanEnd(deleteTextSpan), "")
      }
      for (i in 0 until builder.length) {
        if (builder[i] == ' ') {
          var j = i + 1
          while (j < builder.length && builder[j] == ' ') {
            j++
          }
          val spacesToDelete = j - (i + 1)
          if (spacesToDelete > 0) {
            builder.delete(i, i + spacesToDelete)
          }
        }
      }
      if (builder.isNotEmpty() && builder[0] == ' ') {
        builder.delete(0, 1)
      }
      for (i in 0 until builder.length - 1) {
        if (builder[i] == '\n' && builder[i + 1] == ' ') {
          builder.delete(i + 1, i + 2)
        }
      }
      if (builder.isNotEmpty() && builder[builder.length - 1] == ' ') {
        builder.delete(builder.length - 1, builder.length)
      }
      for (i in 0 until builder.length - 1) {
        if (builder[i] == ' ' && builder[i + 1] == '\n') {
          builder.delete(i, i + 1)
        }
      }
      if (builder.isNotEmpty() && builder[builder.length - 1] == '\n') {
        builder.delete(builder.length - 1, builder.length)
      }
    }
  }
}
