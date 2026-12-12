/*
 * Copyright (C) 2019 The Android Open Source Project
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
package com.google.android.exoplayer2.text.ssa

import android.graphics.Color
import android.graphics.PointF
import android.text.TextUtils
import androidx.annotation.ColorInt
import androidx.annotation.IntDef
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.text.Cue
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.Util
import com.google.common.base.Ascii
import com.google.common.primitives.Ints
import java.util.regex.Pattern

/** Represents a line from an SSA/ASS [V4+ Styles] section. */
internal class SsaStyle private constructor(
    @JvmField val name: String,
    @SsaAlignment @JvmField val alignment: Int,
    @ColorInt @JvmField val primaryColor: Int?,
    @ColorInt @JvmField val outlineColor: Int?,
    @JvmField val fontSize: Float,
    @JvmField val bold: Boolean,
    @JvmField val italic: Boolean,
    @JvmField val underline: Boolean,
    @JvmField val strikeout: Boolean,
    @SsaBorderStyle @JvmField val borderStyle: Int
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
      SSA_ALIGNMENT_UNKNOWN,
      SSA_ALIGNMENT_BOTTOM_LEFT,
      SSA_ALIGNMENT_BOTTOM_CENTER,
      SSA_ALIGNMENT_BOTTOM_RIGHT,
      SSA_ALIGNMENT_MIDDLE_LEFT,
      SSA_ALIGNMENT_MIDDLE_CENTER,
      SSA_ALIGNMENT_MIDDLE_RIGHT,
      SSA_ALIGNMENT_TOP_LEFT,
      SSA_ALIGNMENT_TOP_CENTER,
      SSA_ALIGNMENT_TOP_RIGHT
  )
  annotation class SsaAlignment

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
      SSA_BORDER_STYLE_UNKNOWN,
      SSA_BORDER_STYLE_OUTLINE,
      SSA_BORDER_STYLE_BOX
  )
  annotation class SsaBorderStyle

  companion object {

    private const val TAG = "SsaStyle"

    const val SSA_ALIGNMENT_UNKNOWN = -1
    const val SSA_ALIGNMENT_BOTTOM_LEFT = 1
    const val SSA_ALIGNMENT_BOTTOM_CENTER = 2
    const val SSA_ALIGNMENT_BOTTOM_RIGHT = 3
    const val SSA_ALIGNMENT_MIDDLE_LEFT = 4
    const val SSA_ALIGNMENT_MIDDLE_CENTER = 5
    const val SSA_ALIGNMENT_MIDDLE_RIGHT = 6
    const val SSA_ALIGNMENT_TOP_LEFT = 7
    const val SSA_ALIGNMENT_TOP_CENTER = 8
    const val SSA_ALIGNMENT_TOP_RIGHT = 9

    const val SSA_BORDER_STYLE_UNKNOWN = -1
    const val SSA_BORDER_STYLE_OUTLINE = 1
    const val SSA_BORDER_STYLE_BOX = 3

    @JvmStatic
    fun fromStyleLine(styleLine: String, format: Format): SsaStyle? {
      checkArgument(styleLine.startsWith(SsaDecoder.STYLE_LINE_PREFIX))
      val styleValues = TextUtils.split(styleLine.substring(SsaDecoder.STYLE_LINE_PREFIX.length), ",")
      if (styleValues.size != format.length) {
        Log.w(
            TAG,
            Util.formatInvariant(
                "Skipping malformed 'Style:' line (expected %s values, found %s): '%s'",
                format.length, styleValues.size, styleLine))
        return null
      }
      return try {
        SsaStyle(
            styleValues[format.nameIndex].trim(),
            if (format.alignmentIndex != C.INDEX_UNSET)
              parseAlignment(styleValues[format.alignmentIndex].trim())
            else SSA_ALIGNMENT_UNKNOWN,
            if (format.primaryColorIndex != C.INDEX_UNSET)
              parseColor(styleValues[format.primaryColorIndex].trim())
            else null,
            if (format.outlineColorIndex != C.INDEX_UNSET)
              parseColor(styleValues[format.outlineColorIndex].trim())
            else null,
            if (format.fontSizeIndex != C.INDEX_UNSET)
              parseFontSize(styleValues[format.fontSizeIndex].trim())
            else Cue.DIMEN_UNSET,
            format.boldIndex != C.INDEX_UNSET &&
                parseBooleanValue(styleValues[format.boldIndex].trim()),
            format.italicIndex != C.INDEX_UNSET &&
                parseBooleanValue(styleValues[format.italicIndex].trim()),
            format.underlineIndex != C.INDEX_UNSET &&
                parseBooleanValue(styleValues[format.underlineIndex].trim()),
            format.strikeoutIndex != C.INDEX_UNSET &&
                parseBooleanValue(styleValues[format.strikeoutIndex].trim()),
            if (format.borderStyleIndex != C.INDEX_UNSET)
              parseBorderStyle(styleValues[format.borderStyleIndex].trim())
            else SSA_BORDER_STYLE_UNKNOWN)
      } catch (e: RuntimeException) {
        Log.w(TAG, "Skipping malformed 'Style:' line: '$styleLine'", e)
        null
      }
    }

    private fun parseAlignment(alignmentStr: String): Int {
      try {
        val alignment = alignmentStr.trim().toInt()
        if (isValidAlignment(alignment)) {
          return alignment
        }
      } catch (e: NumberFormatException) {
        // Ignore
      }
      Log.w(TAG, "Ignoring unknown alignment: $alignmentStr")
      return SSA_ALIGNMENT_UNKNOWN
    }

    private fun isValidAlignment(alignment: Int): Boolean {
      return when (alignment) {
        SSA_ALIGNMENT_BOTTOM_CENTER,
        SSA_ALIGNMENT_BOTTOM_LEFT,
        SSA_ALIGNMENT_BOTTOM_RIGHT,
        SSA_ALIGNMENT_MIDDLE_CENTER,
        SSA_ALIGNMENT_MIDDLE_LEFT,
        SSA_ALIGNMENT_MIDDLE_RIGHT,
        SSA_ALIGNMENT_TOP_CENTER,
        SSA_ALIGNMENT_TOP_LEFT,
        SSA_ALIGNMENT_TOP_RIGHT -> true
        else -> false
      }
    }

    private fun parseBorderStyle(borderStyleStr: String): Int {
      try {
        val borderStyle = borderStyleStr.trim().toInt()
        if (isValidBorderStyle(borderStyle)) {
          return borderStyle
        }
      } catch (e: NumberFormatException) {
        // Ignore
      }
      Log.w(TAG, "Ignoring unknown BorderStyle: $borderStyleStr")
      return SSA_BORDER_STYLE_UNKNOWN
    }

    private fun isValidBorderStyle(alignment: Int): Boolean {
      return when (alignment) {
        SSA_BORDER_STYLE_OUTLINE, SSA_BORDER_STYLE_BOX -> true
        else -> false
      }
    }

    @JvmStatic
    @ColorInt
    fun parseColor(ssaColorExpression: String): Int? {
      val abgr: Long = try {
        val parsed = if (ssaColorExpression.startsWith("&H"))
          ssaColorExpression.substring(2).toLong(16)
        else
          ssaColorExpression.toLong()
        checkArgument(parsed <= 0xFFFFFFFFL)
        parsed
      } catch (e: IllegalArgumentException) {
        Log.w(TAG, "Failed to parse color expression: '$ssaColorExpression'", e)
        return null
      }
      val a = Ints.checkedCast(((abgr shr 24) and 0xFF) xor 0xFF)
      val b = Ints.checkedCast((abgr shr 16) and 0xFF)
      val g = Ints.checkedCast((abgr shr 8) and 0xFF)
      val r = Ints.checkedCast(abgr and 0xFF)
      return Color.argb(a, r, g, b)
    }

    private fun parseFontSize(fontSize: String): Float {
      return try {
        fontSize.toFloat()
      } catch (e: NumberFormatException) {
        Log.w(TAG, "Failed to parse font size: '$fontSize'", e)
        Cue.DIMEN_UNSET
      }
    }

    private fun parseBooleanValue(booleanValue: String): Boolean {
      return try {
        val value = booleanValue.toInt()
        value == 1 || value == -1
      } catch (e: NumberFormatException) {
        Log.w(TAG, "Failed to parse boolean value: '$booleanValue'", e)
        false
      }
    }
  }

  internal class Format private constructor(
      @JvmField val nameIndex: Int,
      @JvmField val alignmentIndex: Int,
      @JvmField val primaryColorIndex: Int,
      @JvmField val outlineColorIndex: Int,
      @JvmField val fontSizeIndex: Int,
      @JvmField val boldIndex: Int,
      @JvmField val italicIndex: Int,
      @JvmField val underlineIndex: Int,
      @JvmField val strikeoutIndex: Int,
      @JvmField val borderStyleIndex: Int,
      @JvmField val length: Int
  ) {
    companion object {

      @JvmStatic
      fun fromFormatLine(styleFormatLine: String): Format? {
        var nameIndex = C.INDEX_UNSET
        var alignmentIndex = C.INDEX_UNSET
        var primaryColorIndex = C.INDEX_UNSET
        var outlineColorIndex = C.INDEX_UNSET
        var fontSizeIndex = C.INDEX_UNSET
        var boldIndex = C.INDEX_UNSET
        var italicIndex = C.INDEX_UNSET
        var underlineIndex = C.INDEX_UNSET
        var strikeoutIndex = C.INDEX_UNSET
        var borderStyleIndex = C.INDEX_UNSET
        val keys = TextUtils.split(styleFormatLine.substring(SsaDecoder.STYLE_LINE_PREFIX.length), ",")
        for (i in keys.indices) {
          when (Ascii.toLowerCase(keys[i].trim())) {
            "name" -> nameIndex = i
            "alignment" -> alignmentIndex = i
            "primarycolour" -> primaryColorIndex = i
            "outlinecolour" -> outlineColorIndex = i
            "fontsize" -> fontSizeIndex = i
            "bold" -> boldIndex = i
            "italic" -> italicIndex = i
            "underline" -> underlineIndex = i
            "strikeout" -> strikeoutIndex = i
            "borderstyle" -> borderStyleIndex = i
          }
        }
        return if (nameIndex != C.INDEX_UNSET) {
          Format(
              nameIndex,
              alignmentIndex,
              primaryColorIndex,
              outlineColorIndex,
              fontSizeIndex,
              boldIndex,
              italicIndex,
              underlineIndex,
              strikeoutIndex,
              borderStyleIndex,
              keys.size)
        } else {
          null
        }
      }
    }
  }

  internal class Overrides private constructor(
      @JvmField val alignment: Int,
      @JvmField val position: PointF?
  ) {

    companion object {

      private const val TAG = "SsaStyle.Overrides"

      private val BRACES_PATTERN = Pattern.compile("\\{([^}]*)\\}")
      private const val PADDED_DECIMAL_PATTERN = "\\s*\\d+(?:\\.\\d+)?\\s*"

      private val POSITION_PATTERN =
          Pattern.compile(Util.formatInvariant("\\\\pos\\((%1\$s),(%1\$s)\\)", PADDED_DECIMAL_PATTERN))
      private val MOVE_PATTERN =
          Pattern.compile(
              Util.formatInvariant(
                  "\\\\move\\(%1\$s,%1\$s,(%1\$s),(%1\$s)(?:,%1\$s,%1\$s)?\\)", PADDED_DECIMAL_PATTERN))

      private val ALIGNMENT_OVERRIDE_PATTERN = Pattern.compile("\\\\an(\\d+)")

      @JvmStatic
      fun parseFromDialogue(text: String): Overrides {
        var alignment = SSA_ALIGNMENT_UNKNOWN
        var position: PointF? = null
        val matcher = BRACES_PATTERN.matcher(text)
        while (matcher.find()) {
          val braceContents = checkNotNull(matcher.group(1))!!
          try {
            val parsedPosition = parsePosition(braceContents)
            if (parsedPosition != null) {
              position = parsedPosition
            }
          } catch (e: RuntimeException) {
            // Ignore
          }
          try {
            val parsedAlignment = parseAlignmentOverride(braceContents)
            if (parsedAlignment != SSA_ALIGNMENT_UNKNOWN) {
              alignment = parsedAlignment
            }
          } catch (e: RuntimeException) {
            // Ignore
          }
        }
        return Overrides(alignment, position)
      }

      @JvmStatic
      fun stripStyleOverrides(dialogueLine: String): String {
        return BRACES_PATTERN.matcher(dialogueLine).replaceAll("")
      }

      private fun parsePosition(styleOverride: String): PointF? {
        val positionMatcher = POSITION_PATTERN.matcher(styleOverride)
        val moveMatcher = MOVE_PATTERN.matcher(styleOverride)
        val hasPosition = positionMatcher.find()
        val hasMove = moveMatcher.find()

        val x: String?
        val y: String?
        if (hasPosition) {
          if (hasMove) {
            Log.i(
                TAG,
                "Override has both \\pos(x,y) and \\move(x1,y1,x2,y2); using \\pos values. override='$styleOverride'")
          }
          x = positionMatcher.group(1)
          y = positionMatcher.group(2)
        } else if (hasMove) {
          x = moveMatcher.group(1)
          y = moveMatcher.group(2)
        } else {
          return null
        }
        return PointF(
            checkNotNull(x)!!.trim().toFloat(),
            checkNotNull(y)!!.trim().toFloat())
      }

      private fun parseAlignmentOverride(braceContents: String): Int {
        val matcher = ALIGNMENT_OVERRIDE_PATTERN.matcher(braceContents)
        return if (matcher.find()) {
          parseAlignment(checkNotNull(matcher.group(1))!!)
        } else {
          SSA_ALIGNMENT_UNKNOWN
        }
      }
    }
  }
}
