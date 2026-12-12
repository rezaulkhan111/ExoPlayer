/*
 * Copyright 2021 The Android Open Source Project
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

import android.text.TextUtils
import androidx.annotation.IntDef
import com.google.android.exoplayer2.text.span.TextAnnotation
import com.google.android.exoplayer2.text.span.TextEmphasisSpan
import com.google.common.base.Ascii
import com.google.common.collect.ImmutableSet
import com.google.common.collect.Iterables
import com.google.common.collect.Sets
import java.util.regex.Pattern

/**
 * Represents a tts:textEmphasis attribute.
 */
internal class TextEmphasis private constructor(
    @MarkShape @JvmField val markShape: Int,
    @TextEmphasisSpan.MarkFill @JvmField val markFill: Int,
    @Position @JvmField val position: Int
) {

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
      TextEmphasisSpan.MARK_SHAPE_NONE,
      TextEmphasisSpan.MARK_SHAPE_CIRCLE,
      TextEmphasisSpan.MARK_SHAPE_DOT,
      TextEmphasisSpan.MARK_SHAPE_SESAME,
      MARK_SHAPE_AUTO
  )
  annotation class MarkShape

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
      TextAnnotation.POSITION_UNKNOWN,
      TextAnnotation.POSITION_BEFORE,
      TextAnnotation.POSITION_AFTER,
      POSITION_OUTSIDE
  )
  annotation class Position

  companion object {

    const val MARK_SHAPE_AUTO = -1

    const val POSITION_OUTSIDE = -2

    private val WHITESPACE_PATTERN = Pattern.compile("\\s+")

    private val SINGLE_STYLE_VALUES =
        ImmutableSet.of(TtmlNode.TEXT_EMPHASIS_AUTO, TtmlNode.TEXT_EMPHASIS_NONE)

    private val MARK_SHAPE_VALUES =
        ImmutableSet.of(
            TtmlNode.TEXT_EMPHASIS_MARK_DOT,
            TtmlNode.TEXT_EMPHASIS_MARK_SESAME,
            TtmlNode.TEXT_EMPHASIS_MARK_CIRCLE)

    private val MARK_FILL_VALUES =
        ImmutableSet.of(TtmlNode.TEXT_EMPHASIS_MARK_FILLED, TtmlNode.TEXT_EMPHASIS_MARK_OPEN)

    private val POSITION_VALUES =
        ImmutableSet.of(
            TtmlNode.ANNOTATION_POSITION_AFTER,
            TtmlNode.ANNOTATION_POSITION_BEFORE,
            TtmlNode.ANNOTATION_POSITION_OUTSIDE)

    /**
     * Parses a TTML tts:textEmphasis attribute. Returns null if parsing fails.
     */
    @JvmStatic
    fun parse(value: String?): TextEmphasis? {
      if (value == null) {
        return null
      }

      val parsingValue = Ascii.toLowerCase(value.trim())
      if (parsingValue.isEmpty()) {
        return null
      }

      return parseWords(ImmutableSet.copyOf(TextUtils.split(parsingValue, WHITESPACE_PATTERN)))
    }

    private fun parseWords(nodes: ImmutableSet<String>): TextEmphasis {
      val matchingPositions = Sets.intersection(POSITION_VALUES, nodes)
      val position = when (Iterables.getFirst(matchingPositions, TtmlNode.ANNOTATION_POSITION_OUTSIDE)) {
        TtmlNode.ANNOTATION_POSITION_AFTER -> TextAnnotation.POSITION_AFTER
        TtmlNode.ANNOTATION_POSITION_OUTSIDE -> POSITION_OUTSIDE
        else -> TextAnnotation.POSITION_BEFORE
      }

      val matchingSingleStyles = Sets.intersection(SINGLE_STYLE_VALUES, nodes)
      if (!matchingSingleStyles.isEmpty()) {
        val markShape = when (matchingSingleStyles.iterator().next()) {
          TtmlNode.TEXT_EMPHASIS_NONE -> TextEmphasisSpan.MARK_SHAPE_NONE
          else -> MARK_SHAPE_AUTO
        }
        return TextEmphasis(markShape, TextEmphasisSpan.MARK_FILL_UNKNOWN, position)
      }

      val matchingFills = Sets.intersection(MARK_FILL_VALUES, nodes)
      val matchingShapes = Sets.intersection(MARK_SHAPE_VALUES, nodes)
      if (matchingFills.isEmpty() && matchingShapes.isEmpty()) {
        return TextEmphasis(MARK_SHAPE_AUTO, TextEmphasisSpan.MARK_FILL_UNKNOWN, position)
      }

      val markFill = when (Iterables.getFirst(matchingFills, TtmlNode.TEXT_EMPHASIS_MARK_FILLED)) {
        TtmlNode.TEXT_EMPHASIS_MARK_OPEN -> TextEmphasisSpan.MARK_FILL_OPEN
        else -> TextEmphasisSpan.MARK_FILL_FILLED
      }

      val markShape = when (Iterables.getFirst(matchingShapes, TtmlNode.TEXT_EMPHASIS_MARK_CIRCLE)) {
        TtmlNode.TEXT_EMPHASIS_MARK_DOT -> TextEmphasisSpan.MARK_SHAPE_DOT
        TtmlNode.TEXT_EMPHASIS_MARK_SESAME -> TextEmphasisSpan.MARK_SHAPE_SESAME
        else -> TextEmphasisSpan.MARK_SHAPE_CIRCLE
      }

      return TextEmphasis(markShape, markFill, position)
    }
  }
}
