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
package com.google.android.exoplayer2.text.cea

import android.graphics.Color
import android.graphics.Typeface
import android.text.Layout.Alignment
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.text.Cue
import com.google.android.exoplayer2.text.Subtitle
import com.google.android.exoplayer2.text.SubtitleDecoderException
import com.google.android.exoplayer2.text.SubtitleInputBuffer
import com.google.android.exoplayer2.text.SubtitleOutputBuffer
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.ParsableByteArray
import com.google.android.exoplayer2.util.Util
import java.nio.ByteBuffer
import java.util.ArrayList
import kotlin.math.abs
import kotlin.math.min

/** A [SubtitleDecoder] for CEA-608 (also known as "line 21 captions" and "EIA-608"). */
class Cea608Decoder(
    mimeType: String?,
    accessibilityChannel: Int,
    validDataChannelTimeoutMs: Long
) : CeaDecoder() {

  private val ccData: ParsableByteArray = ParsableByteArray()
  private val packetLength: Int = if (MimeTypes.APPLICATION_MP4CEA608 == mimeType) 2 else 3
  private val selectedField: Int
  private val selectedChannel: Int
  private val validDataChannelTimeoutUs: Long =
      if (validDataChannelTimeoutMs > 0) validDataChannelTimeoutMs * 1000 else C.TIME_UNSET
  private val cueBuilders: ArrayList<CueBuilder> = ArrayList()

  private var currentCueBuilder: CueBuilder = CueBuilder(CC_MODE_UNKNOWN, DEFAULT_CAPTIONS_ROW_COUNT)
  private var cues: List<Cue>? = null
  private var lastCues: List<Cue>? = null

  private var captionMode = 0
  private var captionRowCount = 0

  private var isCaptionValid = false
  private var repeatableControlSet = false
  private var repeatableControlCc1: Byte = 0
  private var repeatableControlCc2: Byte = 0
  private var currentChannel: Int = 0

  private var isInCaptionService = false
  private var lastCueUpdateUs: Long = 0

  init {
    when (accessibilityChannel) {
      1 -> {
        selectedChannel = NTSC_CC_CHANNEL_1
        selectedField = NTSC_CC_FIELD_1
      }
      2 -> {
        selectedChannel = NTSC_CC_CHANNEL_2
        selectedField = NTSC_CC_FIELD_1
      }
      3 -> {
        selectedChannel = NTSC_CC_CHANNEL_1
        selectedField = NTSC_CC_FIELD_2
      }
      4 -> {
        selectedChannel = NTSC_CC_CHANNEL_2
        selectedField = NTSC_CC_FIELD_2
      }
      else -> {
        Log.w(TAG, "Invalid channel. Defaulting to CC1.")
        selectedChannel = NTSC_CC_CHANNEL_1
        selectedField = NTSC_CC_FIELD_1
      }
    }

    setCaptionMode(CC_MODE_UNKNOWN)
    resetCueBuilders()
    isInCaptionService = true
    lastCueUpdateUs = C.TIME_UNSET
  }

  override fun getName(): String {
    return "Cea608Decoder"
  }

  override fun flush() {
    super.flush()
    cues = null
    lastCues = null
    setCaptionMode(CC_MODE_UNKNOWN)
    setCaptionRowCount(DEFAULT_CAPTIONS_ROW_COUNT)
    resetCueBuilders()
    isCaptionValid = false
    repeatableControlSet = false
    repeatableControlCc1 = 0
    repeatableControlCc2 = 0
    currentChannel = NTSC_CC_CHANNEL_1
    isInCaptionService = true
    lastCueUpdateUs = C.TIME_UNSET
  }

  override fun release() {
    // Do nothing
  }

  @Throws(SubtitleDecoderException::class)
  override fun dequeueOutputBuffer(): SubtitleOutputBuffer? {
    var outputBuffer = super.dequeueOutputBuffer()
    if (outputBuffer != null) {
      return outputBuffer
    }
    if (shouldClearStuckCaptions()) {
      outputBuffer = getAvailableOutputBuffer()
      if (outputBuffer != null) {
        cues = emptyList()
        lastCueUpdateUs = getPositionUs()
        val subtitle = createSubtitle()
        outputBuffer.setContent(getPositionUs(), subtitle, Format.OFFSET_SAMPLE_RELATIVE)
        return outputBuffer
      }
    }
    return null
  }

  override fun isNewSubtitleDataAvailable(): Boolean {
    return cues !== lastCues
  }

  override fun createSubtitle(): Subtitle {
    lastCues = cues
    return CeaSubtitle(checkNotNull(cues)!!)
  }

  override fun decode(inputBuffer: SubtitleInputBuffer) {
    val subtitleData: ByteBuffer = checkNotNull(inputBuffer.data)!!
    ccData.reset(subtitleData.array(), subtitleData.limit())
    var captionDataProcessed = false
    while (ccData.bytesLeft() >= packetLength) {
      val ccHeader = if (packetLength == 2) CC_IMPLICIT_DATA_HEADER.toInt() else ccData.readUnsignedByte()

      val ccByte1 = ccData.readUnsignedByte()
      val ccByte2 = ccData.readUnsignedByte()

      if ((ccHeader and CC_TYPE_FLAG) != 0) {
        continue
      }

      if ((ccHeader and CC_FIELD_FLAG) != selectedField) {
        continue
      }

      val ccData1 = (ccByte1 and 0x7F).toByte()
      val ccData2 = (ccByte2 and 0x7F).toByte()

      if (ccData1.toInt() == 0 && ccData2.toInt() == 0) {
        continue
      }

      val previousIsCaptionValid = isCaptionValid
      isCaptionValid =
          (ccHeader and CC_VALID_FLAG) == CC_VALID_FLAG &&
              ODD_PARITY_BYTE_TABLE[ccByte1] &&
              ODD_PARITY_BYTE_TABLE[ccByte2]

      if (isRepeatedCommand(isCaptionValid, ccData1, ccData2)) {
        continue
      }

      if (!isCaptionValid) {
        if (previousIsCaptionValid) {
          resetCueBuilders()
          captionDataProcessed = true
        }
        continue
      }

      maybeUpdateIsInCaptionService(ccData1, ccData2)
      if (!isInCaptionService) {
        continue
      }

      if (!updateAndVerifyCurrentChannel(ccData1)) {
        continue
      }

      if (isCtrlCode(ccData1)) {
        if (isSpecialNorthAmericanChar(ccData1, ccData2)) {
          currentCueBuilder.append(getSpecialNorthAmericanChar(ccData2))
        } else if (isExtendedWestEuropeanChar(ccData1, ccData2)) {
          currentCueBuilder.backspace()
          currentCueBuilder.append(getExtendedWestEuropeanChar(ccData1, ccData2))
        } else if (isMidrowCtrlCode(ccData1, ccData2)) {
          handleMidrowCtrl(ccData2)
        } else if (isPreambleAddressCode(ccData1, ccData2)) {
          handlePreambleAddressCode(ccData1, ccData2)
        } else if (isTabCtrlCode(ccData1, ccData2)) {
          currentCueBuilder.tabOffset = ccData2.toInt() - 0x20
        } else if (isMiscCode(ccData1, ccData2)) {
          handleMiscCode(ccData2)
        }
      } else {
        currentCueBuilder.append(getBasicChar(ccData1))
        if ((ccData2.toInt() and 0xE0) != 0x00) {
          currentCueBuilder.append(getBasicChar(ccData2))
        }
      }
      captionDataProcessed = true
    }

    if (captionDataProcessed) {
      if (captionMode == CC_MODE_ROLL_UP || captionMode == CC_MODE_PAINT_ON) {
        cues = getDisplayCues()
        lastCueUpdateUs = getPositionUs()
      }
    }
  }

  private fun updateAndVerifyCurrentChannel(cc1: Byte): Boolean {
    if (isCtrlCode(cc1)) {
      currentChannel = getChannel(cc1)
    }
    return currentChannel == selectedChannel
  }

  private fun isRepeatedCommand(captionValid: Boolean, cc1: Byte, cc2: Byte): Boolean {
    if (captionValid && isRepeatable(cc1)) {
      if (repeatableControlSet && repeatableControlCc1 == cc1 && repeatableControlCc2 == cc2) {
        repeatableControlSet = false
        return true
      } else {
        repeatableControlSet = true
        repeatableControlCc1 = cc1
        repeatableControlCc2 = cc2
      }
    } else {
      repeatableControlSet = false
    }
    return false
  }

  private fun handleMidrowCtrl(cc2: Byte) {
    currentCueBuilder.append(' ')
    val underline = (cc2.toInt() and 0x01) == 0x01
    val style = (cc2.toInt() shr 1) and 0x07
    currentCueBuilder.setStyle(style, underline)
  }

  private fun handlePreambleAddressCode(cc1: Byte, cc2: Byte) {
    var row = ROW_INDICES[cc1.toInt() and 0x07]
    val nextRowDown = (cc2.toInt() and 0x20) != 0
    if (nextRowDown) {
      row++
    }

    if (row != currentCueBuilder.row) {
      if (captionMode != CC_MODE_ROLL_UP && !currentCueBuilder.isEmpty()) {
        currentCueBuilder = CueBuilder(captionMode, captionRowCount)
        cueBuilders.add(currentCueBuilder)
      }
      currentCueBuilder.row = row
    }

    val isCursor = (cc2.toInt() and 0x10) == 0x10
    val underline = (cc2.toInt() and 0x01) == 0x01
    val cursorOrStyle = (cc2.toInt() shr 1) and 0x07

    currentCueBuilder.setStyle(if (isCursor) STYLE_UNCHANGED else cursorOrStyle, underline)

    if (isCursor) {
      currentCueBuilder.indent = COLUMN_INDICES[cursorOrStyle]
    }
  }

  private fun handleMiscCode(cc2: Byte) {
    when (cc2) {
      CTRL_ROLL_UP_CAPTIONS_2_ROWS -> {
        setCaptionMode(CC_MODE_ROLL_UP)
        setCaptionRowCount(2)
        return
      }
      CTRL_ROLL_UP_CAPTIONS_3_ROWS -> {
        setCaptionMode(CC_MODE_ROLL_UP)
        setCaptionRowCount(3)
        return
      }
      CTRL_ROLL_UP_CAPTIONS_4_ROWS -> {
        setCaptionMode(CC_MODE_ROLL_UP)
        setCaptionRowCount(4)
        return
      }
      CTRL_RESUME_CAPTION_LOADING -> {
        setCaptionMode(CC_MODE_POP_ON)
        return
      }
      CTRL_RESUME_DIRECT_CAPTIONING -> {
        setCaptionMode(CC_MODE_PAINT_ON)
        return
      }
      else -> {}
    }

    if (captionMode == CC_MODE_UNKNOWN) {
      return
    }

    when (cc2) {
      CTRL_ERASE_DISPLAYED_MEMORY -> {
        cues = emptyList()
        if (captionMode == CC_MODE_ROLL_UP || captionMode == CC_MODE_PAINT_ON) {
          resetCueBuilders()
        }
      }
      CTRL_ERASE_NON_DISPLAYED_MEMORY -> resetCueBuilders()
      CTRL_END_OF_CAPTION -> {
        cues = getDisplayCues()
        resetCueBuilders()
      }
      CTRL_CARRIAGE_RETURN -> {
        if (captionMode == CC_MODE_ROLL_UP && !currentCueBuilder.isEmpty()) {
          currentCueBuilder.rollUp()
        }
      }
      CTRL_BACKSPACE -> currentCueBuilder.backspace()
      CTRL_DELETE_TO_END_OF_ROW -> {}
      else -> {}
    }
  }

  private fun getDisplayCues(): List<Cue> {
    var positionAnchor = Cue.ANCHOR_TYPE_END
    val cueBuilderCount = cueBuilders.size
    val cueBuilderCues = ArrayList<Cue?>(cueBuilderCount)
    for (i in 0 until cueBuilderCount) {
      val cue = cueBuilders[i].build(/* forcedPositionAnchor= */ Cue.TYPE_UNSET)
      cueBuilderCues.add(cue)
      if (cue != null) {
        positionAnchor = min(positionAnchor, cue.positionAnchor)
      }
    }

    val displayCues = ArrayList<Cue>(cueBuilderCount)
    for (i in 0 until cueBuilderCount) {
      val bCue = cueBuilderCues[i]
      if (bCue != null) {
        val cue = if (bCue.positionAnchor != positionAnchor) {
          checkNotNull(cueBuilders[i].build(positionAnchor))!!
        } else {
          bCue
        }
        displayCues.add(cue)
      }
    }

    return displayCues
  }

  private fun setCaptionMode(captionMode: Int) {
    if (this.captionMode == captionMode) {
      return
    }

    val oldCaptionMode = this.captionMode
    this.captionMode = captionMode

    if (captionMode == CC_MODE_PAINT_ON) {
      for (i in 0 until cueBuilders.size) {
        cueBuilders[i].captionMode = captionMode
      }
      return
    }

    resetCueBuilders()
    if (oldCaptionMode == CC_MODE_PAINT_ON ||
        captionMode == CC_MODE_ROLL_UP ||
        captionMode == CC_MODE_UNKNOWN) {
      cues = emptyList()
    }
  }

  private fun setCaptionRowCount(captionRowCount: Int) {
    this.captionRowCount = captionRowCount
    currentCueBuilder.captionRowCount = captionRowCount
  }

  private fun resetCueBuilders() {
    currentCueBuilder.reset(captionMode)
    cueBuilders.clear()
    cueBuilders.add(currentCueBuilder)
  }

  private fun maybeUpdateIsInCaptionService(cc1: Byte, cc2: Byte) {
    if (isXdsControlCode(cc1)) {
      isInCaptionService = false
    } else if (isServiceSwitchCommand(cc1)) {
      when (cc2) {
        CTRL_TEXT_RESTART,
        CTRL_RESUME_TEXT_DISPLAY -> isInCaptionService = false
        CTRL_END_OF_CAPTION,
        CTRL_RESUME_CAPTION_LOADING,
        CTRL_RESUME_DIRECT_CAPTIONING,
        CTRL_ROLL_UP_CAPTIONS_2_ROWS,
        CTRL_ROLL_UP_CAPTIONS_3_ROWS,
        CTRL_ROLL_UP_CAPTIONS_4_ROWS -> isInCaptionService = true
        else -> {}
      }
    }
  }

  private class CueBuilder(var captionMode: Int, var captionRowCount: Int) {

    val cueStyles: MutableList<CueStyle> = ArrayList()
    val rolledUpCaptions: MutableList<SpannableString> = ArrayList()
    val captionStringBuilder: StringBuilder = StringBuilder()

    var row: Int = BASE_ROW
    var indent: Int = 0
    var tabOffset: Int = 0

    init {
      reset(captionMode)
    }

    fun reset(captionMode: Int) {
      this.captionMode = captionMode
      cueStyles.clear()
      rolledUpCaptions.clear()
      captionStringBuilder.setLength(0)
      row = BASE_ROW
      indent = 0
      tabOffset = 0
    }

    fun isEmpty(): Boolean {
      return cueStyles.isEmpty() &&
          rolledUpCaptions.isEmpty() &&
          captionStringBuilder.length == 0
    }

    fun setStyle(style: Int, underline: Boolean) {
      cueStyles.add(CueStyle(style, underline, captionStringBuilder.length))
    }

    fun backspace() {
      val length = captionStringBuilder.length
      if (length > 0) {
        captionStringBuilder.delete(length - 1, length)
        for (i in cueStyles.size - 1 downTo 0) {
          val style = cueStyles[i]
          if (style.start == length) {
            style.start--
          } else {
            break
          }
        }
      }
    }

    fun append(text: Char) {
      if (captionStringBuilder.length < SCREEN_CHARWIDTH) {
        captionStringBuilder.append(text)
      }
    }

    fun rollUp() {
      rolledUpCaptions.add(buildCurrentLine())
      captionStringBuilder.setLength(0)
      cueStyles.clear()
      val numRows = min(captionRowCount, row)
      while (rolledUpCaptions.size >= numRows) {
        rolledUpCaptions.removeAt(0)
      }
    }

    fun build(forcedPositionAnchor: Int): Cue? {
      val startPadding = indent + tabOffset
      val maxTextLength = SCREEN_CHARWIDTH - startPadding
      val cueString = SpannableStringBuilder()
      for (i in 0 until rolledUpCaptions.size) {
        cueString.append(Util.truncateAscii(rolledUpCaptions[i], maxTextLength))
        cueString.append('\n')
      }
      cueString.append(Util.truncateAscii(buildCurrentLine(), maxTextLength))

      if (cueString.length == 0) {
        return null
      }

      val positionAnchor: Int
      val endPadding = SCREEN_CHARWIDTH - startPadding - cueString.length
      val startEndPaddingDelta = startPadding - endPadding
      if (forcedPositionAnchor != Cue.TYPE_UNSET) {
        positionAnchor = forcedPositionAnchor
      } else if (captionMode == CC_MODE_POP_ON &&
          (abs(startEndPaddingDelta) < 3 || endPadding < 0)) {
        positionAnchor = Cue.ANCHOR_TYPE_MIDDLE
      } else if (captionMode == CC_MODE_POP_ON && startEndPaddingDelta > 0) {
        positionAnchor = Cue.ANCHOR_TYPE_END
      } else {
        positionAnchor = Cue.ANCHOR_TYPE_START
      }

      val position: Float = when (positionAnchor) {
        Cue.ANCHOR_TYPE_MIDDLE -> 0.5f
        Cue.ANCHOR_TYPE_END -> {
          val pos = (SCREEN_CHARWIDTH - endPadding).toFloat() / SCREEN_CHARWIDTH
          pos * 0.8f + 0.1f
        }
        Cue.ANCHOR_TYPE_START -> {
          val pos = startPadding.toFloat() / SCREEN_CHARWIDTH
          pos * 0.8f + 0.1f
        }
        else -> {
          val pos = startPadding.toFloat() / SCREEN_CHARWIDTH
          pos * 0.8f + 0.1f
        }
      }

      var line: Int = if (row > (BASE_ROW / 2)) {
        row - BASE_ROW - 2
      } else {
        if (captionMode == CC_MODE_ROLL_UP) row - (captionRowCount - 1) else row
      }

      return Cue.Builder()
          .setText(cueString)
          .setTextAlignment(Alignment.ALIGN_NORMAL)
          .setLine(line.toFloat(), Cue.LINE_TYPE_NUMBER)
          .setPosition(position)
          .setPositionAnchor(positionAnchor)
          .build()
    }

    private fun buildCurrentLine(): SpannableString {
      val builder = SpannableStringBuilder(captionStringBuilder)
      val length = builder.length

      var underlineStartPosition = C.INDEX_UNSET
      var italicStartPosition = C.INDEX_UNSET
      var colorStartPosition = 0
      var color = Color.WHITE

      var nextItalic = false
      var nextColor = Color.WHITE

      for (i in 0 until cueStyles.size) {
        val cueStyle = cueStyles[i]
        val underline = cueStyle.underline
        val style = cueStyle.style
        if (style != STYLE_UNCHANGED) {
          nextItalic = style == STYLE_ITALICS
          nextColor = if (style == STYLE_ITALICS) nextColor else STYLE_COLORS[style]
        }

        val position = cueStyle.start
        val nextPosition = if ((i + 1) < cueStyles.size) cueStyles[i + 1].start else length
        if (position == nextPosition) {
          continue
        }

        if (underlineStartPosition != C.INDEX_UNSET && !underline) {
          setUnderlineSpan(builder, underlineStartPosition, position)
          underlineStartPosition = C.INDEX_UNSET
        } else if (underlineStartPosition == C.INDEX_UNSET && underline) {
          underlineStartPosition = position
        }
        if (italicStartPosition != C.INDEX_UNSET && !nextItalic) {
          setItalicSpan(builder, italicStartPosition, position)
          italicStartPosition = C.INDEX_UNSET
        } else if (italicStartPosition == C.INDEX_UNSET && nextItalic) {
          italicStartPosition = position
        }
        if (nextColor != color) {
          setColorSpan(builder, colorStartPosition, position, color)
          color = nextColor
          colorStartPosition = position
        }
      }

      if (underlineStartPosition != C.INDEX_UNSET && underlineStartPosition != length) {
        setUnderlineSpan(builder, underlineStartPosition, length)
      }
      if (italicStartPosition != C.INDEX_UNSET && italicStartPosition != length) {
        setItalicSpan(builder, italicStartPosition, length)
      }
      if (colorStartPosition != length) {
        setColorSpan(builder, colorStartPosition, length, color)
      }

      return SpannableString(builder)
    }

    class CueStyle(val style: Int, val underline: Boolean, var start: Int)

    companion object {
      private const val SCREEN_CHARWIDTH = 32
      private const val BASE_ROW = 15

      private fun setUnderlineSpan(builder: SpannableStringBuilder, start: Int, end: Int) {
        builder.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      }

      private fun setItalicSpan(builder: SpannableStringBuilder, start: Int, end: Int) {
        builder.setSpan(StyleSpan(Typeface.ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      }

      private fun setColorSpan(
          builder: SpannableStringBuilder, start: Int, end: Int, color: Int) {
        if (color == Color.WHITE) {
          return
        }
        builder.setSpan(ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      }
    }
  }

  private fun shouldClearStuckCaptions(): Boolean {
    if (validDataChannelTimeoutUs == C.TIME_UNSET || lastCueUpdateUs == C.TIME_UNSET) {
      return false
    }
    val elapsedUs = getPositionUs() - lastCueUpdateUs
    return elapsedUs >= validDataChannelTimeoutUs
  }

  companion object {
    const val MIN_DATA_CHANNEL_TIMEOUT_MS = 16_000L

    private const val TAG = "Cea608Decoder"

    private const val CC_VALID_FLAG = 0x04
    private const val CC_TYPE_FLAG = 0x02
    private const val CC_FIELD_FLAG = 0x01

    private const val NTSC_CC_FIELD_1 = 0x00
    private const val NTSC_CC_FIELD_2 = 0x01
    private const val NTSC_CC_CHANNEL_1 = 0x00
    private const val NTSC_CC_CHANNEL_2 = 0x01

    private const val CC_MODE_UNKNOWN = 0
    private const val CC_MODE_ROLL_UP = 1
    private const val CC_MODE_POP_ON = 2
    private const val CC_MODE_PAINT_ON = 3

    private val ROW_INDICES = intArrayOf(11, 1, 3, 12, 14, 5, 7, 9)
    private val COLUMN_INDICES = intArrayOf(0, 4, 8, 12, 16, 20, 24, 28)

    private val STYLE_COLORS = intArrayOf(
        Color.WHITE, Color.GREEN, Color.BLUE, Color.CYAN, Color.RED, Color.YELLOW, Color.MAGENTA
    )
    private const val STYLE_ITALICS = 0x07
    private const val STYLE_UNCHANGED = 0x08

    private const val DEFAULT_CAPTIONS_ROW_COUNT = 4

    private const val CC_IMPLICIT_DATA_HEADER: Byte = 0xFC.toByte()

    private const val CTRL_RESUME_CAPTION_LOADING: Byte = 0x20
    private const val CTRL_BACKSPACE: Byte = 0x21
    private const val CTRL_DELETE_TO_END_OF_ROW: Byte = 0x24
    private const val CTRL_ROLL_UP_CAPTIONS_2_ROWS: Byte = 0x25
    private const val CTRL_ROLL_UP_CAPTIONS_3_ROWS: Byte = 0x26
    private const val CTRL_ROLL_UP_CAPTIONS_4_ROWS: Byte = 0x27
    private const val CTRL_RESUME_DIRECT_CAPTIONING: Byte = 0x29
    private const val CTRL_TEXT_RESTART: Byte = 0x2A
    private const val CTRL_RESUME_TEXT_DISPLAY: Byte = 0x2B
    private const val CTRL_ERASE_DISPLAYED_MEMORY: Byte = 0x2C
    private const val CTRL_CARRIAGE_RETURN: Byte = 0x2D
    private const val CTRL_ERASE_NON_DISPLAYED_MEMORY: Byte = 0x2E
    private const val CTRL_END_OF_CAPTION: Byte = 0x2F

    private val BASIC_CHARACTER_SET = intArrayOf(
        0x20, 0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27,
        0x28, 0x29, 0xE1, 0x2B, 0x2C, 0x2D, 0x2E, 0x2F,
        0x30, 0x31, 0x32, 0x33, 0x34, 0x35, 0x36, 0x37,
        0x38, 0x39, 0x3A, 0x3B, 0x3C, 0x3D, 0x3E, 0x3F,
        0x40, 0x41, 0x42, 0x43, 0x44, 0x45, 0x46, 0x47,
        0x48, 0x49, 0x4A, 0x4B, 0x4C, 0x4D, 0x4E, 0x4F,
        0x50, 0x51, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57,
        0x58, 0x59, 0x5A, 0x5B, 0xE9, 0x5D, 0xED, 0xF3,
        0xFA, 0x61, 0x62, 0x63, 0x64, 0x65, 0x66, 0x67,
        0x68, 0x69, 0x6A, 0x6B, 0x6C, 0x6D, 0x6E, 0x6F,
        0x70, 0x71, 0x72, 0x73, 0x74, 0x75, 0x76, 0x77,
        0x78, 0x79, 0x7A, 0xE7, 0xF7, 0xD1, 0xF1, 0x25A0
    )

    private val SPECIAL_CHARACTER_SET = intArrayOf(
        0xAE, 0xB0, 0xBD, 0xBF, 0x2122, 0xA2, 0xA3, 0x266A,
        0x266A, 0xE0, 0x20, 0xE8, 0xE2, 0xEA, 0xEE, 0xF4, 0xFB
    )

    private val SPECIAL_ES_FR_CHARACTER_SET = intArrayOf(
        0xC1, 0xC9, 0xD3, 0xDA, 0xDC, 0xFC, 0x2018, 0xA1,
        0x2A, 0x27, 0x2014, 0xA9, 0x2120, 0x2022, 0x201C, 0x201D,
        0xC0, 0xC2, 0xC7, 0xC8, 0xCA, 0xCB, 0xEB, 0xCE,
        0xCF, 0xEF, 0xD4, 0xD9, 0xF9, 0xDB, 0xAB, 0xBB
    )

    private val SPECIAL_PT_DE_CHARACTER_SET = intArrayOf(
        0xC3, 0xE3, 0xCD, 0xCC, 0xEC, 0xD2, 0xF2, 0xD5,
        0xF5, 0x7B, 0x7D, 0x5C, 0x5E, 0x5F, 0x7C, 0x7E,
        0xC4, 0xE4, 0xD6, 0xF6, 0xDF, 0xA5, 0xA4, 0x2502,
        0xC5, 0xE5, 0xD8, 0xF8, 0x250C, 0x2510, 0x2514, 0x2518
    )

    private val ODD_PARITY_BYTE_TABLE = booleanArrayOf(
        false, true, true, false, true, false, false, true,
        true, false, false, true, false, true, true, false,
        true, false, false, true, false, true, true, false,
        false, true, true, false, true, false, false, true,
        true, false, false, true, false, true, true, false,
        false, true, true, false, true, false, false, true,
        false, true, true, false, true, false, false, true,
        true, false, false, true, false, true, true, false,
        true, false, false, true, false, true, true, false,
        false, true, true, false, true, false, false, true,
        false, true, true, false, true, false, false, true,
        true, false, false, true, false, true, true, false,
        false, true, true, false, true, false, false, true,
        true, false, false, true, false, true, true, false,
        true, false, false, true, false, true, true, false,
        false, true, true, false, true, false, false, true,
        true, false, false, true, false, true, true, false,
        false, true, true, false, true, false, false, true,
        false, true, true, false, true, false, false, true,
        true, false, false, true, false, true, true, false,
        false, true, true, false, true, false, false, true,
        true, false, false, true, false, true, true, false,
        true, false, false, true, false, true, true, false,
        false, true, true, false, true, false, false, true,
        false, true, true, false, true, false, false, true,
        true, false, false, true, false, true, true, false,
        true, false, false, true, false, true, true, false,
        false, true, true, false, true, false, false, true,
        true, false, false, true, false, true, true, false,
        false, true, true, false, true, false, false, true,
        false, true, true, false, true, false, false, true,
        true, false, false, true, false, true, true, false
    )

    private fun getBasicChar(ccData: Byte): Char {
      val index = (ccData.toInt() and 0x7F) - 0x20
      return BASIC_CHARACTER_SET[index].toChar()
    }

    private fun isSpecialNorthAmericanChar(cc1: Byte, cc2: Byte): Boolean {
      return ((cc1.toInt() and 0xF7) == 0x11) && ((cc2.toInt() and 0xF0) == 0x30)
    }

    private fun getSpecialNorthAmericanChar(ccData: Byte): Char {
      val index = ccData.toInt() and 0x0F
      return SPECIAL_CHARACTER_SET[index].toChar()
    }

    private fun isExtendedWestEuropeanChar(cc1: Byte, cc2: Byte): Boolean {
      return ((cc1.toInt() and 0xF6) == 0x12) && ((cc2.toInt() and 0xE0) == 0x20)
    }

    private fun getExtendedWestEuropeanChar(cc1: Byte, cc2: Byte): Char {
      return if ((cc1.toInt() and 0x01) == 0x00) {
        getExtendedEsFrChar(cc2)
      } else {
        getExtendedPtDeChar(cc2)
      }
    }

    private fun getExtendedEsFrChar(ccData: Byte): Char {
      val index = ccData.toInt() and 0x1F
      return SPECIAL_ES_FR_CHARACTER_SET[index].toChar()
    }

    private fun getExtendedPtDeChar(ccData: Byte): Char {
      val index = ccData.toInt() and 0x1F
      return SPECIAL_PT_DE_CHARACTER_SET[index].toChar()
    }

    private fun isCtrlCode(cc1: Byte): Boolean {
      return (cc1.toInt() and 0xE0) == 0x00
    }

    private fun getChannel(cc1: Byte): Int {
      return (cc1.toInt() shr 3) and 0x1
    }

    private fun isMidrowCtrlCode(cc1: Byte, cc2: Byte): Boolean {
      return ((cc1.toInt() and 0xF7) == 0x11) && ((cc2.toInt() and 0xF0) == 0x20)
    }

    private fun isPreambleAddressCode(cc1: Byte, cc2: Byte): Boolean {
      return ((cc1.toInt() and 0xF0) == 0x10) && ((cc2.toInt() and 0xC0) == 0x40)
    }

    private fun isTabCtrlCode(cc1: Byte, cc2: Byte): Boolean {
      val c2 = cc2.toInt()
      return ((cc1.toInt() and 0xF7) == 0x17) && (c2 >= 0x21 && c2 <= 0x23)
    }

    private fun isMiscCode(cc1: Byte, cc2: Byte): Boolean {
      return ((cc1.toInt() and 0xF6) == 0x14) && ((cc2.toInt() and 0xF0) == 0x20)
    }

    private fun isRepeatable(cc1: Byte): Boolean {
      return (cc1.toInt() and 0xF0) == 0x10
    }

    private fun isXdsControlCode(cc1: Byte): Boolean {
      val c1 = cc1.toInt()
      return 0x01 <= c1 && c1 <= 0x0F
    }

    private fun isServiceSwitchCommand(cc1: Byte): Boolean {
      return (cc1.toInt() and 0xF6) == 0x14
    }
  }
}
