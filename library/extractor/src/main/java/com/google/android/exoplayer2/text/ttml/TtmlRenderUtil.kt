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

import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import com.google.android.exoplayer2.text.Cue
import com.google.android.exoplayer2.text.span.HorizontalTextInVerticalContextSpan
import com.google.android.exoplayer2.text.span.RubySpan
import com.google.android.exoplayer2.text.span.SpanUtil
import com.google.android.exoplayer2.text.span.TextAnnotation
import com.google.android.exoplayer2.text.span.TextEmphasisSpan
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Log
import java.util.ArrayDeque
import java.util.Deque

/** Package internal utility class to render styled [TtmlNode]s. */
internal object TtmlRenderUtil {

  private const val TAG = "TtmlRenderUtil"

  @JvmStatic
  fun resolveStyle(
      style: TtmlStyle?, styleIds: Array<String>?, globalStyles: Map<String, TtmlStyle>
  ): TtmlStyle? {
    if (style == null) {
      if (styleIds == null) {
        return null
      } else if (styleIds.size == 1) {
        return globalStyles[styleIds[0]]
      } else if (styleIds.size > 1) {
        val chainedStyle = TtmlStyle()
        for (id in styleIds) {
          chainedStyle.chain(globalStyles[id])
        }
        return chainedStyle
      }
    } else {
      if (styleIds != null && styleIds.size == 1) {
        return style.chain(globalStyles[styleIds[0]])
      } else if (styleIds != null && styleIds.size > 1) {
        for (id in styleIds) {
          style.chain(globalStyles[id])
        }
        return style
      }
    }
    return style
  }

  @JvmStatic
  fun applyStylesToSpan(
      builder: Spannable,
      start: Int,
      end: Int,
      style: TtmlStyle,
      parent: TtmlNode?,
      globalStyles: Map<String, TtmlStyle>,
      verticalType: Int
  ) {
    if (style.getStyle() != TtmlStyle.UNSPECIFIED) {
      builder.setSpan(
          StyleSpan(style.getStyle()), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    if (style.isLinethrough()) {
      builder.setSpan(StrikethroughSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    if (style.isUnderline()) {
      builder.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    if (style.hasFontColor) {
      SpanUtil.addOrReplaceSpan(
          builder,
          ForegroundColorSpan(style.getFontColor()),
          start,
          end,
          Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    if (style.hasBackgroundColor) {
      SpanUtil.addOrReplaceSpan(
          builder,
          BackgroundColorSpan(style.getBackgroundColor()),
          start,
          end,
          Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    if (style.fontFamily != null) {
      SpanUtil.addOrReplaceSpan(
          builder,
          TypefaceSpan(style.fontFamily),
          start,
          end,
          Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    if (style.textEmphasis != null) {
      val textEmphasis = checkNotNull(style.textEmphasis)!!
      val markShape: Int
      val markFill: Int
      if (textEmphasis.markShape == TextEmphasis.MARK_SHAPE_AUTO) {
        markShape =
            if (verticalType == Cue.VERTICAL_TYPE_LR || verticalType == Cue.VERTICAL_TYPE_RL)
              TextEmphasisSpan.MARK_SHAPE_SESAME
            else TextEmphasisSpan.MARK_SHAPE_CIRCLE
        markFill = TextEmphasisSpan.MARK_FILL_FILLED
      } else {
        markShape = textEmphasis.markShape
        markFill = textEmphasis.markFill
      }

      val position: Int =
          if (textEmphasis.position == TextEmphasis.POSITION_OUTSIDE)
            TextAnnotation.POSITION_BEFORE
          else textEmphasis.position

      SpanUtil.addOrReplaceSpan(
          builder,
          TextEmphasisSpan(markShape, markFill, position),
          start,
          end,
          Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    when (style.rubyType) {
      TtmlStyle.RUBY_TYPE_BASE -> {
        val containerNode = findRubyContainerNode(parent, globalStyles)
        if (containerNode != null) {
          val textNode = findRubyTextNode(containerNode, globalStyles)
          if (textNode != null) {
            var rubyText: String? = null
            if (textNode.childCount == 1 && textNode.getChild(0).text != null) {
              rubyText = checkNotNull(textNode.getChild(0).text)
            } else {
              Log.i(TAG, "Skipping rubyText node without exactly one text child.")
            }
            if (rubyText != null) {
              val textStyle = resolveStyle(textNode.style, textNode.getStyleIds(), globalStyles)

              var rubyPosition =
                  textStyle?.rubyPosition ?: TextAnnotation.POSITION_UNKNOWN

              if (rubyPosition == TextAnnotation.POSITION_UNKNOWN) {
                val containerStyle =
                    resolveStyle(containerNode.style, containerNode.getStyleIds(), globalStyles)
                rubyPosition = containerStyle?.rubyPosition ?: rubyPosition
              }

              builder.setSpan(
                  RubySpan(rubyText, rubyPosition), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
          }
        }
      }
      TtmlStyle.RUBY_TYPE_DELIMITER, TtmlStyle.RUBY_TYPE_TEXT -> {
        builder.setSpan(DeleteTextSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      }
      TtmlStyle.RUBY_TYPE_CONTAINER, TtmlStyle.UNSPECIFIED -> {}
      else -> {}
    }
    if (style.getTextCombine()) {
      SpanUtil.addOrReplaceSpan(
          builder,
          HorizontalTextInVerticalContextSpan(),
          start,
          end,
          Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    when (style.fontSizeUnit) {
      TtmlStyle.FONT_SIZE_UNIT_PIXEL ->
        SpanUtil.addOrReplaceSpan(
            builder,
            AbsoluteSizeSpan(style.fontSize.toInt(), true),
            start,
            end,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      TtmlStyle.FONT_SIZE_UNIT_EM ->
        SpanUtil.addOrReplaceSpan(
            builder,
            RelativeSizeSpan(style.fontSize),
            start,
            end,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      TtmlStyle.FONT_SIZE_UNIT_PERCENT ->
        SpanUtil.addOrReplaceSpan(
            builder,
            RelativeSizeSpan(style.fontSize / 100),
            start,
            end,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      TtmlStyle.UNSPECIFIED -> {}
    }
  }

  private fun findRubyTextNode(
      rubyContainerNode: TtmlNode, globalStyles: Map<String, TtmlStyle>
  ): TtmlNode? {
    val childNodesStack: Deque<TtmlNode> = ArrayDeque()
    childNodesStack.push(rubyContainerNode)
    while (!childNodesStack.isEmpty()) {
      val childNode = childNodesStack.pop()
      val style = resolveStyle(childNode.style, childNode.getStyleIds(), globalStyles)
      if (style != null && style.rubyType == TtmlStyle.RUBY_TYPE_TEXT) {
        return childNode
      }
      for (i in childNode.childCount - 1 downTo 0) {
        childNodesStack.push(childNode.getChild(i))
      }
    }
    return null
  }

  private fun findRubyContainerNode(
      node: TtmlNode?, globalStyles: Map<String, TtmlStyle>
  ): TtmlNode? {
    var currentNode = node
    while (currentNode != null) {
      val style = resolveStyle(currentNode.style, currentNode.getStyleIds(), globalStyles)
      if (style != null && style.rubyType == TtmlStyle.RUBY_TYPE_CONTAINER) {
        return currentNode
      }
      currentNode = currentNode.parent
    }
    return null
  }

  @JvmStatic
  fun endParagraph(builder: SpannableStringBuilder) {
    var position = builder.length - 1
    while (position >= 0 && builder[position] == ' ') {
      position--
    }
    if (position >= 0 && builder[position] != '\n') {
      builder.append('\n')
    }
  }

  @JvmStatic
  fun applyTextElementSpacePolicy(`in`: String): String {
    var out = `in`.replace("\r\n", "\n")
    out = out.replace(" *\n *".toRegex(), "\n")
    out = out.replace("\n", " ")
    out = out.replace("[ \t\\x0B\\f\r]+".toRegex(), " ")
    return out
  }
}
