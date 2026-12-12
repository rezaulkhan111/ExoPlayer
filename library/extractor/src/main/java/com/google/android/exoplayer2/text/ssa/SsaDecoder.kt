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
package com.google.android.exoplayer2.text.ssa

import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.text.Cue
import com.google.android.exoplayer2.text.SimpleSubtitleDecoder
import com.google.android.exoplayer2.text.Subtitle
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.ParsableByteArray
import com.google.android.exoplayer2.util.Util
import com.google.android.exoplayer2.util.Util.castNonNull
import com.google.common.base.Ascii
import java.util.ArrayList
import java.util.LinkedHashMap
import java.util.regex.Pattern

/** A [SimpleSubtitleDecoder] for SSA/ASS. */
class SsaDecoder @JvmOverloads constructor(
    initializationData: List<ByteArray>? = null
) : SimpleSubtitleDecoder("SsaDecoder") {

  private val haveInitializationData: Boolean
  private val dialogueFormatFromInitializationData: SsaDialogueFormat?
  private var styles: Map<String, SsaStyle>? = null

  private var screenWidth: Float = Cue.DIMEN_UNSET
  private var screenHeight: Float = Cue.DIMEN_UNSET

  init {
    if (initializationData != null && initializationData.isNotEmpty()) {
      haveInitializationData = true
      val formatLine = Util.fromUtf8Bytes(initializationData[0])
      checkArgument(formatLine.startsWith(FORMAT_LINE_PREFIX))
      dialogueFormatFromInitializationData =
          checkNotNull(SsaDialogueFormat.fromFormatLine(formatLine))
      parseHeader(ParsableByteArray(initializationData[1]))
    } else {
      haveInitializationData = false
      dialogueFormatFromInitializationData = null
    }
  }

  override fun decode(data: ByteArray, length: Int, reset: Boolean): Subtitle {
    val cues = ArrayList<List<Cue>>()
    val cueTimesUs = ArrayList<Long>()

    val parsableData = ParsableByteArray(data, length)
    if (!haveInitializationData) {
      parseHeader(parsableData)
    }
    parseEventBody(parsableData, cues, cueTimesUs)
    return SsaSubtitle(cues, cueTimesUs)
  }

  private fun parseHeader(data: ParsableByteArray) {
    var currentLine: String?
    while (data.readLine().also { currentLine = it } != null) {
      if ("[Script Info]".equals(currentLine, ignoreCase = true)) {
        parseScriptInfo(data)
      } else if ("[V4+ Styles]".equals(currentLine, ignoreCase = true)) {
        styles = parseStyles(data)
      } else if ("[V4 Styles]".equals(currentLine, ignoreCase = true)) {
        Log.i(TAG, "[V4 Styles] are not supported")
      } else if ("[Events]".equals(currentLine, ignoreCase = true)) {
        return
      }
    }
  }

  private fun parseScriptInfo(data: ParsableByteArray) {
    var currentLine: String?
    while (data.readLine().also { currentLine = it } != null &&
        (data.bytesLeft() == 0 || data.peekUnsignedByte() != '['.code)) {
      val infoNameAndValue = currentLine!!.split(":".toRegex()).toTypedArray()
      if (infoNameAndValue.size != 2) {
        continue
      }
      when (Ascii.toLowerCase(infoNameAndValue[0].trim())) {
        "playresx" -> {
          try {
            screenWidth = infoNameAndValue[1].trim().toFloat()
          } catch (e: NumberFormatException) {
            // Ignore
          }
        }
        "playresy" -> {
          try {
            screenHeight = infoNameAndValue[1].trim().toFloat()
          } catch (e: NumberFormatException) {
            // Ignore
          }
        }
      }
    }
  }

  private fun parseEventBody(data: ParsableByteArray, cues: MutableList<List<Cue>>, cueTimesUs: MutableList<Long>) {
    var format: SsaDialogueFormat? = if (haveInitializationData) dialogueFormatFromInitializationData else null
    var currentLine: String?
    while (data.readLine().also { currentLine = it } != null) {
      if (currentLine!!.startsWith(FORMAT_LINE_PREFIX)) {
        format = SsaDialogueFormat.fromFormatLine(currentLine!!)
      } else if (currentLine!!.startsWith(DIALOGUE_LINE_PREFIX)) {
        if (format == null) {
          Log.w(TAG, "Skipping dialogue line before complete format: $currentLine")
          continue
        }
        parseDialogueLine(currentLine!!, format, cues, cueTimesUs)
      }
    }
  }

  private fun parseDialogueLine(
      dialogueLine: String,
      format: SsaDialogueFormat,
      cues: MutableList<List<Cue>>,
      cueTimesUs: MutableList<Long>
  ) {
    checkArgument(dialogueLine.startsWith(DIALOGUE_LINE_PREFIX))
    val lineValues =
        dialogueLine.substring(DIALOGUE_LINE_PREFIX.length).split(",".toRegex(), format.length).toTypedArray()
    if (lineValues.size != format.length) {
      Log.w(TAG, "Skipping dialogue line with fewer columns than format: $dialogueLine")
      return
    }

    val startTimeUs = parseTimecodeUs(lineValues[format.startTimeIndex])
    if (startTimeUs == C.TIME_UNSET) {
      Log.w(TAG, "Skipping invalid timing: $dialogueLine")
      return
    }

    val endTimeUs = parseTimecodeUs(lineValues[format.endTimeIndex])
    if (endTimeUs == C.TIME_UNSET) {
      Log.w(TAG, "Skipping invalid timing: $dialogueLine")
      return
    }

    val currentStyles = styles
    val style =
        if (currentStyles != null && format.styleIndex != C.INDEX_UNSET)
          currentStyles[lineValues[format.styleIndex].trim()]
        else null
    val rawText = lineValues[format.textIndex]
    val styleOverrides = SsaStyle.Overrides.parseFromDialogue(rawText)
    val text =
        SsaStyle.Overrides.stripStyleOverrides(rawText)
            .replace("\\N", "\n")
            .replace("\\n", "\n")
            .replace("\\h", "\u00A0")
    val cue = createCue(text, style, styleOverrides, screenWidth, screenHeight)

    val startTimeIndex = addCuePlacerholderByTime(startTimeUs, cueTimesUs, cues)
    val endTimeIndex = addCuePlacerholderByTime(endTimeUs, cueTimesUs, cues)
    for (i in startTimeIndex until endTimeIndex) {
      (cues[i] as MutableList<Cue>).add(cue)
    }
  }

  companion object {

    const val FORMAT_LINE_PREFIX = "Format:"
    const val STYLE_LINE_PREFIX = "Style:"

    private const val TAG = "SsaDecoder"
    private const val DIALOGUE_LINE_PREFIX = "Dialogue:"
    private const val DEFAULT_MARGIN = 0.05f

    private val SSA_TIMECODE_PATTERN = Pattern.compile("(?:(\\d+):)?(\\d+):(\\d+)[:.](\\d+)")

    private fun parseStyles(data: ParsableByteArray): Map<String, SsaStyle> {
      val styles = LinkedHashMap<String, SsaStyle>()
      var formatInfo: SsaStyle.Format? = null
      var currentLine: String?
      while (data.readLine().also { currentLine = it } != null &&
          (data.bytesLeft() == 0 || data.peekUnsignedByte() != '['.code)) {
        if (currentLine!!.startsWith(FORMAT_LINE_PREFIX)) {
          formatInfo = SsaStyle.Format.fromFormatLine(currentLine!!)
        } else if (currentLine!!.startsWith(STYLE_LINE_PREFIX)) {
          if (formatInfo == null) {
            Log.w(TAG, "Skipping 'Style:' line before 'Format:' line: $currentLine")
            continue
          }
          val style = SsaStyle.fromStyleLine(currentLine!!, formatInfo)
          if (style != null) {
            styles[style.name] = style
          }
        }
      }
      return styles
    }

    private fun parseTimecodeUs(timeString: String): Long {
      val matcher = SSA_TIMECODE_PATTERN.matcher(timeString.trim())
      if (!matcher.matches()) {
        return C.TIME_UNSET
      }
      var timestampUs =
          castNonNull(matcher.group(1))!!.toLong() * 60 * 60 * C.MICROS_PER_SECOND
      timestampUs += castNonNull(matcher.group(2))!!.toLong() * 60 * C.MICROS_PER_SECOND
      timestampUs += castNonNull(matcher.group(3))!!.toLong() * C.MICROS_PER_SECOND
      timestampUs += castNonNull(matcher.group(4))!!.toLong() * 10000
      return timestampUs
    }

    private fun createCue(
        text: String,
        style: SsaStyle?,
        styleOverrides: SsaStyle.Overrides,
        screenWidth: Float,
        screenHeight: Float
    ): Cue {
      val spannableText = SpannableString(text)
      val cue = Cue.Builder().setText(spannableText)

      if (style != null) {
        if (style.primaryColor != null) {
          spannableText.setSpan(
              ForegroundColorSpan(style.primaryColor),
              0,
              spannableText.length,
              SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (style.borderStyle == SsaStyle.SSA_BORDER_STYLE_BOX && style.outlineColor != null) {
          spannableText.setSpan(
              BackgroundColorSpan(style.outlineColor),
              0,
              spannableText.length,
              SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (style.fontSize != Cue.DIMEN_UNSET && screenHeight != Cue.DIMEN_UNSET) {
          cue.setTextSize(
              style.fontSize / screenHeight, Cue.TEXT_SIZE_TYPE_FRACTIONAL_IGNORE_PADDING)
        }
        if (style.bold && style.italic) {
          spannableText.setSpan(
              StyleSpan(Typeface.BOLD_ITALIC),
              0,
              spannableText.length,
              SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else if (style.bold) {
          spannableText.setSpan(
              StyleSpan(Typeface.BOLD),
              0,
              spannableText.length,
              SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else if (style.italic) {
          spannableText.setSpan(
              StyleSpan(Typeface.ITALIC),
              0,
              spannableText.length,
              SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (style.underline) {
          spannableText.setSpan(
              UnderlineSpan(),
              0,
              spannableText.length,
              SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (style.strikeout) {
          spannableText.setSpan(
              StrikethroughSpan(),
              0,
              spannableText.length,
              SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
      }

      val alignment: Int = if (styleOverrides.alignment != SsaStyle.SSA_ALIGNMENT_UNKNOWN) {
        styleOverrides.alignment
      } else style?.alignment ?: SsaStyle.SSA_ALIGNMENT_UNKNOWN

      cue.setTextAlignment(toTextAlignment(alignment))
          .setPositionAnchor(toPositionAnchor(alignment))
          .setLineAnchor(toLineAnchor(alignment))

      if (styleOverrides.position != null &&
          screenHeight != Cue.DIMEN_UNSET &&
          screenWidth != Cue.DIMEN_UNSET) {
        cue.setPosition(styleOverrides.position.x / screenWidth)
        cue.setLine(styleOverrides.position.y / screenHeight, Cue.LINE_TYPE_FRACTION)
      } else {
        cue.setPosition(computeDefaultLineOrPosition(cue.positionAnchor))
        cue.setLine(computeDefaultLineOrPosition(cue.lineAnchor), Cue.LINE_TYPE_FRACTION)
      }

      return cue.build()
    }

    private fun toTextAlignment(alignment: Int): Layout.Alignment? {
      return when (alignment) {
        SsaStyle.SSA_ALIGNMENT_BOTTOM_LEFT,
        SsaStyle.SSA_ALIGNMENT_MIDDLE_LEFT,
        SsaStyle.SSA_ALIGNMENT_TOP_LEFT -> Layout.Alignment.ALIGN_NORMAL
        SsaStyle.SSA_ALIGNMENT_BOTTOM_CENTER,
        SsaStyle.SSA_ALIGNMENT_MIDDLE_CENTER,
        SsaStyle.SSA_ALIGNMENT_TOP_CENTER -> Layout.Alignment.ALIGN_CENTER
        SsaStyle.SSA_ALIGNMENT_BOTTOM_RIGHT,
        SsaStyle.SSA_ALIGNMENT_MIDDLE_RIGHT,
        SsaStyle.SSA_ALIGNMENT_TOP_RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
        SsaStyle.SSA_ALIGNMENT_UNKNOWN -> null
        else -> {
          Log.w(TAG, "Unknown alignment: $alignment")
          null
        }
      }
    }

    private fun toLineAnchor(alignment: Int): Int {
      return when (alignment) {
        SsaStyle.SSA_ALIGNMENT_BOTTOM_LEFT,
        SsaStyle.SSA_ALIGNMENT_BOTTOM_CENTER,
        SsaStyle.SSA_ALIGNMENT_BOTTOM_RIGHT -> Cue.ANCHOR_TYPE_END
        SsaStyle.SSA_ALIGNMENT_MIDDLE_LEFT,
        SsaStyle.SSA_ALIGNMENT_MIDDLE_CENTER,
        SsaStyle.SSA_ALIGNMENT_MIDDLE_RIGHT -> Cue.ANCHOR_TYPE_MIDDLE
        SsaStyle.SSA_ALIGNMENT_TOP_LEFT,
        SsaStyle.SSA_ALIGNMENT_TOP_CENTER,
        SsaStyle.SSA_ALIGNMENT_TOP_RIGHT -> Cue.ANCHOR_TYPE_START
        SsaStyle.SSA_ALIGNMENT_UNKNOWN -> Cue.TYPE_UNSET
        else -> {
          Log.w(TAG, "Unknown alignment: $alignment")
          Cue.TYPE_UNSET
        }
      }
    }

    private fun toPositionAnchor(alignment: Int): Int {
      return when (alignment) {
        SsaStyle.SSA_ALIGNMENT_BOTTOM_LEFT,
        SsaStyle.SSA_ALIGNMENT_MIDDLE_LEFT,
        SsaStyle.SSA_ALIGNMENT_TOP_LEFT -> Cue.ANCHOR_TYPE_START
        SsaStyle.SSA_ALIGNMENT_BOTTOM_CENTER,
        SsaStyle.SSA_ALIGNMENT_MIDDLE_CENTER,
        SsaStyle.SSA_ALIGNMENT_TOP_CENTER -> Cue.ANCHOR_TYPE_MIDDLE
        SsaStyle.SSA_ALIGNMENT_BOTTOM_RIGHT,
        SsaStyle.SSA_ALIGNMENT_MIDDLE_RIGHT,
        SsaStyle.SSA_ALIGNMENT_TOP_RIGHT -> Cue.ANCHOR_TYPE_END
        SsaStyle.SSA_ALIGNMENT_UNKNOWN -> Cue.TYPE_UNSET
        else -> {
          Log.w(TAG, "Unknown alignment: $alignment")
          Cue.TYPE_UNSET
        }
      }
    }

    private fun computeDefaultLineOrPosition(anchor: Int): Float {
      return when (anchor) {
        Cue.ANCHOR_TYPE_START -> DEFAULT_MARGIN
        Cue.ANCHOR_TYPE_MIDDLE -> 0.5f
        Cue.ANCHOR_TYPE_END -> 1.0f - DEFAULT_MARGIN
        Cue.TYPE_UNSET -> Cue.DIMEN_UNSET
        else -> Cue.DIMEN_UNSET
      }
    }

    private fun addCuePlacerholderByTime(
        timeUs: Long, sortedCueTimesUs: MutableList<Long>, cues: MutableList<List<Cue>>
    ): Int {
      var insertionIndex = 0
      for (i in sortedCueTimesUs.size - 1 downTo 0) {
        if (sortedCueTimesUs[i] == timeUs) {
          return i
        }

        if (sortedCueTimesUs[i] < timeUs) {
          insertionIndex = i + 1
          break
        }
      }
      sortedCueTimesUs.add(insertionIndex, timeUs)
      cues.add(
          insertionIndex,
          if (insertionIndex == 0) ArrayList() else ArrayList(cues[insertionIndex - 1]))
      return insertionIndex
    }
  }
}
