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
package com.google.android.exoplayer2.text.subrip

import android.text.Html
import android.text.Spanned
import android.text.TextUtils
import com.google.android.exoplayer2.text.Cue
import com.google.android.exoplayer2.text.SimpleSubtitleDecoder
import com.google.android.exoplayer2.text.Subtitle
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.LongArray
import com.google.android.exoplayer2.util.ParsableByteArray
import java.util.ArrayList
import java.util.regex.Matcher
import java.util.regex.Pattern

/** A [SimpleSubtitleDecoder] for SubRip. */
class SubripDecoder : SimpleSubtitleDecoder("SubripDecoder") {

  private val textBuilder: StringBuilder = StringBuilder()
  private val tags: ArrayList<String> = ArrayList()

  override fun decode(data: ByteArray, length: Int, reset: Boolean): Subtitle {
    val cues = ArrayList<Cue>()
    val cueTimesUs = LongArray()
    val subripData = ParsableByteArray(data, length)

    var currentLine: String?
    while (subripData.readLine().also { currentLine = it } != null) {
      if (currentLine!!.isEmpty()) {
        continue
      }

      try {
        currentLine.toInt()
      } catch (e: NumberFormatException) {
        Log.w(TAG, "Skipping invalid index: $currentLine")
        continue
      }

      currentLine = subripData.readLine()
      if (currentLine == null) {
        Log.w(TAG, "Unexpected end")
        break
      }

      val matcher = SUBRIP_TIMING_LINE.matcher(currentLine)
      if (matcher.matches()) {
        cueTimesUs.add(parseTimecode(matcher, /* groupOffset= */ 1))
        cueTimesUs.add(parseTimecode(matcher, /* groupOffset= */ 6))
      } else {
        Log.w(TAG, "Skipping invalid timing: $currentLine")
        continue
      }

      textBuilder.setLength(0)
      tags.clear()
      currentLine = subripData.readLine()
      while (!TextUtils.isEmpty(currentLine)) {
        if (textBuilder.length > 0) {
          textBuilder.append("<br>")
        }
        textBuilder.append(processLine(currentLine!!, tags))
        currentLine = subripData.readLine()
      }

      val text: Spanned = Html.fromHtml(textBuilder.toString())

      var alignmentTag: String? = null
      for (i in 0 until tags.size) {
        val tag = tags[i]
        if (tag.matches(Regex(SUBRIP_ALIGNMENT_TAG))) {
          alignmentTag = tag
          break
        }
      }
      cues.add(buildCue(text, alignmentTag))
      cues.add(Cue.EMPTY)
    }

    val cuesArray = cues.toTypedArray()
    val cueTimesUsArray = cueTimesUs.toArray()
    return SubripSubtitle(cuesArray, cueTimesUsArray)
  }

  private fun processLine(line: String, tags: ArrayList<String>): String {
    val trimmedLine = line.trim()

    var removedCharacterCount = 0
    val processedLine = StringBuilder(trimmedLine)
    val matcher = SUBRIP_TAG_PATTERN.matcher(trimmedLine)
    while (matcher.find()) {
      val tag = matcher.group()
      tags.add(tag)
      val start = matcher.start() - removedCharacterCount
      val tagLength = tag.length
      processedLine.replace(start, start + tagLength, "")
      removedCharacterCount += tagLength
    }

    return processedLine.toString()
  }

  private fun buildCue(text: Spanned, alignmentTag: String?): Cue {
    val cue = Cue.Builder().setText(text)
    if (alignmentTag == null) {
      return cue.build()
    }

    when (alignmentTag) {
      ALIGN_BOTTOM_LEFT, ALIGN_MID_LEFT, ALIGN_TOP_LEFT -> cue.setPositionAnchor(Cue.ANCHOR_TYPE_START)
      ALIGN_BOTTOM_RIGHT, ALIGN_MID_RIGHT, ALIGN_TOP_RIGHT -> cue.setPositionAnchor(Cue.ANCHOR_TYPE_END)
      ALIGN_BOTTOM_MID, ALIGN_MID_MID, ALIGN_TOP_MID -> cue.setPositionAnchor(Cue.ANCHOR_TYPE_MIDDLE)
      else -> cue.setPositionAnchor(Cue.ANCHOR_TYPE_MIDDLE)
    }

    when (alignmentTag) {
      ALIGN_BOTTOM_LEFT, ALIGN_BOTTOM_MID, ALIGN_BOTTOM_RIGHT -> cue.setLineAnchor(Cue.ANCHOR_TYPE_END)
      ALIGN_TOP_LEFT, ALIGN_TOP_MID, ALIGN_TOP_RIGHT -> cue.setLineAnchor(Cue.ANCHOR_TYPE_START)
      ALIGN_MID_LEFT, ALIGN_MID_MID, ALIGN_MID_RIGHT -> cue.setLineAnchor(Cue.ANCHOR_TYPE_MIDDLE)
      else -> cue.setLineAnchor(Cue.ANCHOR_TYPE_MIDDLE)
    }

    return cue.setPosition(getFractionalPositionForAnchorType(cue.positionAnchor))
        .setLine(getFractionalPositionForAnchorType(cue.lineAnchor), Cue.LINE_TYPE_FRACTION)
        .build()
  }

  companion object {

    private const val START_FRACTION = 0.08f
    private const val END_FRACTION = 1 - START_FRACTION
    private const val MID_FRACTION = 0.5f

    private const val TAG = "SubripDecoder"

    private const val SUBRIP_TIMECODE = "(?:(\\d+):)?(\\d+):(\\d+)(?:,(\\d+))?"
    private val SUBRIP_TIMING_LINE =
        Pattern.compile("\\s*($SUBRIP_TIMECODE)\\s*-->\\s*($SUBRIP_TIMECODE)\\s*")

    private val SUBRIP_TAG_PATTERN = Pattern.compile("\\{\\\\.*?\\}")
    private const val SUBRIP_ALIGNMENT_TAG = "\\{\\\\an[1-9]\\}"

    private const val ALIGN_BOTTOM_LEFT = "{\\an1}"
    private const val ALIGN_BOTTOM_MID = "{\\an2}"
    private const val ALIGN_BOTTOM_RIGHT = "{\\an3}"
    private const val ALIGN_MID_LEFT = "{\\an4}"
    private const val ALIGN_MID_MID = "{\\an5}"
    private const val ALIGN_MID_RIGHT = "{\\an6}"
    private const val ALIGN_TOP_LEFT = "{\\an7}"
    private const val ALIGN_TOP_MID = "{\\an8}"
    private const val ALIGN_TOP_RIGHT = "{\\an9}"

    private fun parseTimecode(matcher: Matcher, groupOffset: Int): Long {
      val hours = matcher.group(groupOffset + 1)
      var timestampMs = if (hours != null) hours.toLong() * 60 * 60 * 1000 else 0
      timestampMs += checkNotNull(matcher.group(groupOffset + 2))!!.toLong() * 60 * 1000
      timestampMs += checkNotNull(matcher.group(groupOffset + 3))!!.toLong() * 1000
      val millis = matcher.group(groupOffset + 4)
      if (millis != null) {
        timestampMs += millis.toLong()
      }
      return timestampMs * 1000
    }

    @JvmStatic
    internal fun getFractionalPositionForAnchorType(anchorType: Int): Float {
      return when (anchorType) {
        Cue.ANCHOR_TYPE_START -> START_FRACTION
        Cue.ANCHOR_TYPE_MIDDLE -> MID_FRACTION
        Cue.ANCHOR_TYPE_END -> END_FRACTION
        Cue.TYPE_UNSET -> throw IllegalArgumentException()
        else -> throw IllegalArgumentException()
      }
    }
  }
}
