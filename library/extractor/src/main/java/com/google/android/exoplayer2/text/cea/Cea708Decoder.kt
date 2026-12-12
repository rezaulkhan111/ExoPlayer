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
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.text.Cue
import com.google.android.exoplayer2.text.Subtitle
import com.google.android.exoplayer2.text.SubtitleDecoder
import com.google.android.exoplayer2.text.SubtitleInputBuffer
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkIndex
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.CodecSpecificDataUtil
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.ParsableBitArray
import com.google.android.exoplayer2.util.ParsableByteArray
import java.nio.ByteBuffer
import java.util.ArrayList

/** A [SubtitleDecoder] for CEA-708 (also known as "EIA-708"). */
class Cea708Decoder(
    accessibilityChannel: Int,
    initializationData: List<ByteArray>?
) : CeaDecoder() {

  private val ccData: ParsableByteArray = ParsableByteArray()
  private val captionChannelPacketData: ParsableBitArray = ParsableBitArray()
  private var previousSequenceNumber: Int = C.INDEX_UNSET
  private val isWideAspectRatio: Boolean =
      initializationData != null &&
          CodecSpecificDataUtil.parseCea708InitializationData(initializationData)

  private val selectedServiceNumber: Int =
      if (accessibilityChannel == Format.NO_VALUE) 1 else accessibilityChannel
  private val cueInfoBuilders: Array<CueInfoBuilder> = Array(NUM_WINDOWS) { CueInfoBuilder() }

  private var currentCueInfoBuilder: CueInfoBuilder = cueInfoBuilders[0]
  private var cues: List<Cue>? = null
  private var lastCues: List<Cue>? = null

  private var currentDtvCcPacket: DtvCcPacket? = null
  private var currentWindow: Int = 0

  override fun getName(): String {
    return "Cea708Decoder"
  }

  override fun flush() {
    super.flush()
    cues = null
    lastCues = null
    currentWindow = 0
    currentCueInfoBuilder = cueInfoBuilders[currentWindow]
    resetCueBuilders()
    currentDtvCcPacket = null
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
    val inputBufferData = subtitleData.array()
    ccData.reset(inputBufferData, subtitleData.limit())
    while (ccData.bytesLeft() >= 3) {
      val ccTypeAndValid = ccData.readUnsignedByte() and 0x07

      val ccType = ccTypeAndValid and (DTVCC_PACKET_DATA or DTVCC_PACKET_START)
      val ccValid = (ccTypeAndValid and CC_VALID_FLAG) == CC_VALID_FLAG
      val ccData1 = ccData.readUnsignedByte().toByte()
      val ccData2 = ccData.readUnsignedByte().toByte()

      if (ccType != DTVCC_PACKET_DATA && ccType != DTVCC_PACKET_START) {
        continue
      }

      if (!ccValid) {
        continue
      }

      var packet = currentDtvCcPacket
      if (ccType == DTVCC_PACKET_START) {
        finalizeCurrentPacket()

        val sequenceNumber = (ccData1.toInt() and 0xC0) shr 6
        if (previousSequenceNumber != C.INDEX_UNSET &&
            sequenceNumber != (previousSequenceNumber + 1) % 4) {
          resetCueBuilders()
          Log.w(
              TAG,
              "Sequence number discontinuity. previous=" +
                  previousSequenceNumber +
                  " current=" +
                  sequenceNumber)
        }
        previousSequenceNumber = sequenceNumber

        var packetSize = ccData1.toInt() and 0x3F
        if (packetSize == 0) {
          packetSize = 64
        }

        packet = DtvCcPacket(sequenceNumber, packetSize)
        currentDtvCcPacket = packet
        packet.packetData[packet.currentIndex++] = ccData2
      } else {
        checkArgument(ccType == DTVCC_PACKET_DATA)

        if (packet == null) {
          Log.e(TAG, "Encountered DTVCC_PACKET_DATA before DTVCC_PACKET_START")
          continue
        }

        packet.packetData[packet.currentIndex++] = ccData1
        packet.packetData[packet.currentIndex++] = ccData2
      }

      if (packet.currentIndex == (packet.packetSize * 2 - 1)) {
        finalizeCurrentPacket()
      }
    }
  }

  private fun finalizeCurrentPacket() {
    val packet = currentDtvCcPacket ?: return
    processCurrentPacket(packet)
    currentDtvCcPacket = null
  }

  private fun processCurrentPacket(packet: DtvCcPacket) {
    if (packet.currentIndex != (packet.packetSize * 2 - 1)) {
      Log.d(
          TAG,
          "DtvCcPacket ended prematurely; size is " +
              (packet.packetSize * 2 - 1) +
              ", but current index is " +
              packet.currentIndex +
              " (sequence number " +
              packet.sequenceNumber +
              ");")
    }

    var cuesNeedUpdate = false

    captionChannelPacketData.reset(packet.packetData, packet.currentIndex)
    while (captionChannelPacketData.bitsLeft() > 0) {
      var serviceNumber = captionChannelPacketData.readBits(3)
      val blockSize = captionChannelPacketData.readBits(5)
      if (serviceNumber == 7) {
        captionChannelPacketData.skipBits(2)
        serviceNumber = captionChannelPacketData.readBits(6)
        if (serviceNumber < 7) {
          Log.w(TAG, "Invalid extended service number: $serviceNumber")
        }
      }

      if (blockSize == 0) {
        if (serviceNumber != 0) {
          Log.w(TAG, "serviceNumber is non-zero ($serviceNumber) when blockSize is 0")
        }
        break
      }

      if (serviceNumber != selectedServiceNumber) {
        captionChannelPacketData.skipBytes(blockSize)
        continue
      }

      val endBlockPosition = captionChannelPacketData.position + (blockSize * 8)
      while (captionChannelPacketData.position < endBlockPosition) {
        var command = captionChannelPacketData.readBits(8)
        if (command != COMMAND_EXT1) {
          if (command <= GROUP_C0_END) {
            handleC0Command(command)
          } else if (command <= GROUP_G0_END) {
            handleG0Character(command)
            cuesNeedUpdate = true
          } else if (command <= GROUP_C1_END) {
            handleC1Command(command)
            cuesNeedUpdate = true
          } else if (command <= GROUP_G1_END) {
            handleG1Character(command)
            cuesNeedUpdate = true
          } else {
            Log.w(TAG, "Invalid base command: $command")
          }
        } else {
          command = captionChannelPacketData.readBits(8)
          if (command <= GROUP_C2_END) {
            handleC2Command(command)
          } else if (command <= GROUP_G2_END) {
            handleG2Character(command)
            cuesNeedUpdate = true
          } else if (command <= GROUP_C3_END) {
            handleC3Command(command)
          } else if (command <= GROUP_G3_END) {
            handleG3Character(command)
            cuesNeedUpdate = true
          } else {
            Log.w(TAG, "Invalid extended command: $command")
          }
        }
      }
    }

    if (cuesNeedUpdate) {
      cues = getDisplayCues()
    }
  }

  private fun handleC0Command(command: Int) {
    when (command) {
      COMMAND_NUL -> {}
      COMMAND_ETX -> cues = getDisplayCues()
      COMMAND_BS -> currentCueInfoBuilder.backspace()
      COMMAND_FF -> resetCueBuilders()
      COMMAND_CR -> currentCueInfoBuilder.append('\n')
      COMMAND_HCR -> {}
      else -> {
        if (command in COMMAND_EXT1_START..COMMAND_EXT1_END) {
          Log.w(TAG, "Currently unsupported COMMAND_EXT1 Command: $command")
          captionChannelPacketData.skipBits(8)
        } else if (command in COMMAND_P16_START..COMMAND_P16_END) {
          Log.w(TAG, "Currently unsupported COMMAND_P16 Command: $command")
          captionChannelPacketData.skipBits(16)
        } else {
          Log.w(TAG, "Invalid C0 command: $command")
        }
      }
    }
  }

  private fun handleC1Command(command: Int) {
    val window: Int
    when (command) {
      COMMAND_CW0,
      COMMAND_CW1,
      COMMAND_CW2,
      COMMAND_CW3,
      COMMAND_CW4,
      COMMAND_CW5,
      COMMAND_CW6,
      COMMAND_CW7 -> {
        window = command - COMMAND_CW0
        if (currentWindow != window) {
          currentWindow = window
          currentCueInfoBuilder = cueInfoBuilders[window]
        }
      }
      COMMAND_CLW -> {
        for (i in 1..NUM_WINDOWS) {
          if (captionChannelPacketData.readBit()) {
            cueInfoBuilders[NUM_WINDOWS - i].clear()
          }
        }
      }
      COMMAND_DSW -> {
        for (i in 1..NUM_WINDOWS) {
          if (captionChannelPacketData.readBit()) {
            cueInfoBuilders[NUM_WINDOWS - i].isVisible = true
          }
        }
      }
      COMMAND_HDW -> {
        for (i in 1..NUM_WINDOWS) {
          if (captionChannelPacketData.readBit()) {
            cueInfoBuilders[NUM_WINDOWS - i].isVisible = false
          }
        }
      }
      COMMAND_TGW -> {
        for (i in 1..NUM_WINDOWS) {
          if (captionChannelPacketData.readBit()) {
            val cueInfoBuilder = cueInfoBuilders[NUM_WINDOWS - i]
            cueInfoBuilder.isVisible = !cueInfoBuilder.isVisible
          }
        }
      }
      COMMAND_DLW -> {
        for (i in 1..NUM_WINDOWS) {
          if (captionChannelPacketData.readBit()) {
            cueInfoBuilders[NUM_WINDOWS - i].reset()
          }
        }
      }
      COMMAND_DLY -> captionChannelPacketData.skipBits(8)
      COMMAND_DLC -> {}
      COMMAND_RST -> resetCueBuilders()
      COMMAND_SPA -> {
        if (!currentCueInfoBuilder.isDefined) {
          captionChannelPacketData.skipBits(16)
        } else {
          handleSetPenAttributes()
        }
      }
      COMMAND_SPC -> {
        if (!currentCueInfoBuilder.isDefined) {
          captionChannelPacketData.skipBits(24)
        } else {
          handleSetPenColor()
        }
      }
      COMMAND_SPL -> {
        if (!currentCueInfoBuilder.isDefined) {
          captionChannelPacketData.skipBits(16)
        } else {
          handleSetPenLocation()
        }
      }
      COMMAND_SWA -> {
        if (!currentCueInfoBuilder.isDefined) {
          captionChannelPacketData.skipBits(32)
        } else {
          handleSetWindowAttributes()
        }
      }
      COMMAND_DF0,
      COMMAND_DF1,
      COMMAND_DF2,
      COMMAND_DF3,
      COMMAND_DF4,
      COMMAND_DF5,
      COMMAND_DF6,
      COMMAND_DF7 -> {
        window = command - COMMAND_DF0
        handleDefineWindow(window)
        if (currentWindow != window) {
          currentWindow = window
          currentCueInfoBuilder = cueInfoBuilders[window]
        }
      }
      else -> Log.w(TAG, "Invalid C1 command: $command")
    }
  }

  private fun handleC2Command(command: Int) {
    if (command <= 0x07) {
      // Do nothing
    } else if (command <= 0x0F) {
      captionChannelPacketData.skipBits(8)
    } else if (command <= 0x17) {
      captionChannelPacketData.skipBits(16)
    } else if (command <= 0x1F) {
      captionChannelPacketData.skipBits(24)
    }
  }

  private fun handleC3Command(command: Int) {
    if (command <= 0x87) {
      captionChannelPacketData.skipBits(32)
    } else if (command <= 0x8F) {
      captionChannelPacketData.skipBits(40)
    } else if (command <= 0x9F) {
      captionChannelPacketData.skipBits(2)
      val length = captionChannelPacketData.readBits(6)
      captionChannelPacketData.skipBits(8 * length)
    }
  }

  private fun handleG0Character(characterCode: Int) {
    if (characterCode == CHARACTER_MN) {
      currentCueInfoBuilder.append('\u266B')
    } else {
      currentCueInfoBuilder.append((characterCode and 0xFF).toChar())
    }
  }

  private fun handleG1Character(characterCode: Int) {
    currentCueInfoBuilder.append((characterCode and 0xFF).toChar())
  }

  private fun handleG2Character(characterCode: Int) {
    when (characterCode) {
      CHARACTER_TSP -> currentCueInfoBuilder.append('\u0020')
      CHARACTER_NBTSP -> currentCueInfoBuilder.append('\u00A0')
      CHARACTER_ELLIPSIS -> currentCueInfoBuilder.append('\u2026')
      CHARACTER_BIG_CARONS -> currentCueInfoBuilder.append('\u0160')
      CHARACTER_BIG_OE -> currentCueInfoBuilder.append('\u0152')
      CHARACTER_SOLID_BLOCK -> currentCueInfoBuilder.append('\u2588')
      CHARACTER_OPEN_SINGLE_QUOTE -> currentCueInfoBuilder.append('\u2018')
      CHARACTER_CLOSE_SINGLE_QUOTE -> currentCueInfoBuilder.append('\u2019')
      CHARACTER_OPEN_DOUBLE_QUOTE -> currentCueInfoBuilder.append('\u201C')
      CHARACTER_CLOSE_DOUBLE_QUOTE -> currentCueInfoBuilder.append('\u201D')
      CHARACTER_BOLD_BULLET -> currentCueInfoBuilder.append('\u2022')
      CHARACTER_TM -> currentCueInfoBuilder.append('\u2122')
      CHARACTER_SMALL_CARONS -> currentCueInfoBuilder.append('\u0161')
      CHARACTER_SMALL_OE -> currentCueInfoBuilder.append('\u0153')
      CHARACTER_SM -> currentCueInfoBuilder.append('\u2120')
      CHARACTER_DIAERESIS_Y -> currentCueInfoBuilder.append('\u0178')
      CHARACTER_ONE_EIGHTH -> currentCueInfoBuilder.append('\u215B')
      CHARACTER_THREE_EIGHTHS -> currentCueInfoBuilder.append('\u215C')
      CHARACTER_FIVE_EIGHTHS -> currentCueInfoBuilder.append('\u215D')
      CHARACTER_SEVEN_EIGHTHS -> currentCueInfoBuilder.append('\u215E')
      CHARACTER_VERTICAL_BORDER -> currentCueInfoBuilder.append('\u2502')
      CHARACTER_UPPER_RIGHT_BORDER -> currentCueInfoBuilder.append('\u2510')
      CHARACTER_LOWER_LEFT_BORDER -> currentCueInfoBuilder.append('\u2514')
      CHARACTER_HORIZONTAL_BORDER -> currentCueInfoBuilder.append('\u2500')
      CHARACTER_LOWER_RIGHT_BORDER -> currentCueInfoBuilder.append('\u2518')
      CHARACTER_UPPER_LEFT_BORDER -> currentCueInfoBuilder.append('\u250C')
      else -> Log.w(TAG, "Invalid G2 character: $characterCode")
    }
  }

  private fun handleG3Character(characterCode: Int) {
    if (characterCode == 0xA0) {
      currentCueInfoBuilder.append('\u33C4')
    } else {
      Log.w(TAG, "Invalid G3 character: $characterCode")
      currentCueInfoBuilder.append('_')
    }
  }

  private fun handleSetPenAttributes() {
    val textTag = captionChannelPacketData.readBits(4)
    val offset = captionChannelPacketData.readBits(2)
    val penSize = captionChannelPacketData.readBits(2)
    val italicsToggle = captionChannelPacketData.readBit()
    val underlineToggle = captionChannelPacketData.readBit()
    val edgeType = captionChannelPacketData.readBits(3)
    val fontStyle = captionChannelPacketData.readBits(3)

    currentCueInfoBuilder.setPenAttributes(
        textTag, offset, penSize, italicsToggle, underlineToggle, edgeType, fontStyle)
  }

  private fun handleSetPenColor() {
    val foregroundO = captionChannelPacketData.readBits(2)
    val foregroundR = captionChannelPacketData.readBits(2)
    val foregroundG = captionChannelPacketData.readBits(2)
    val foregroundB = captionChannelPacketData.readBits(2)
    val foregroundColor =
        CueInfoBuilder.getArgbColorFromCeaColor(foregroundR, foregroundG, foregroundB, foregroundO)
    val backgroundO = captionChannelPacketData.readBits(2)
    val backgroundR = captionChannelPacketData.readBits(2)
    val backgroundG = captionChannelPacketData.readBits(2)
    val backgroundB = captionChannelPacketData.readBits(2)
    val backgroundColor =
        CueInfoBuilder.getArgbColorFromCeaColor(backgroundR, backgroundG, backgroundB, backgroundO)
    captionChannelPacketData.skipBits(2)
    val edgeR = captionChannelPacketData.readBits(2)
    val edgeG = captionChannelPacketData.readBits(2)
    val edgeB = captionChannelPacketData.readBits(2)
    val edgeColor = CueInfoBuilder.getArgbColorFromCeaColor(edgeR, edgeG, edgeB)

    currentCueInfoBuilder.setPenColor(foregroundColor, backgroundColor, edgeColor)
  }

  private fun handleSetPenLocation() {
    captionChannelPacketData.skipBits(4)
    val row = captionChannelPacketData.readBits(4)
    captionChannelPacketData.skipBits(2)
    val column = captionChannelPacketData.readBits(6)

    currentCueInfoBuilder.setPenLocation(row, column)
  }

  private fun handleSetWindowAttributes() {
    val fillO = captionChannelPacketData.readBits(2)
    val fillR = captionChannelPacketData.readBits(2)
    val fillG = captionChannelPacketData.readBits(2)
    val fillB = captionChannelPacketData.readBits(2)
    val fillColor = CueInfoBuilder.getArgbColorFromCeaColor(fillR, fillG, fillB, fillO)
    var borderType = captionChannelPacketData.readBits(2)
    val borderR = captionChannelPacketData.readBits(2)
    val borderG = captionChannelPacketData.readBits(2)
    val borderB = captionChannelPacketData.readBits(2)
    val borderColor = CueInfoBuilder.getArgbColorFromCeaColor(borderR, borderG, borderB)
    if (captionChannelPacketData.readBit()) {
      borderType = borderType or 0x04
    }
    val wordWrapToggle = captionChannelPacketData.readBit()
    val printDirection = captionChannelPacketData.readBits(2)
    val scrollDirection = captionChannelPacketData.readBits(2)
    val justification = captionChannelPacketData.readBits(2)
    captionChannelPacketData.skipBits(8)

    currentCueInfoBuilder.setWindowAttributes(
        fillColor,
        borderColor,
        wordWrapToggle,
        borderType,
        printDirection,
        scrollDirection,
        justification)
  }

  private fun handleDefineWindow(window: Int) {
    val cueInfoBuilder = cueInfoBuilders[window]

    captionChannelPacketData.skipBits(2)
    val visible = captionChannelPacketData.readBit()
    val rowLock = captionChannelPacketData.readBit()
    val columnLock = captionChannelPacketData.readBit()
    val priority = captionChannelPacketData.readBits(3)
    val relativePositioning = captionChannelPacketData.readBit()
    val verticalAnchor = captionChannelPacketData.readBits(7)
    val horizontalAnchor = captionChannelPacketData.readBits(8)
    val anchorId = captionChannelPacketData.readBits(4)
    val rowCount = captionChannelPacketData.readBits(4)
    captionChannelPacketData.skipBits(2)
    val columnCount = captionChannelPacketData.readBits(6)
    captionChannelPacketData.skipBits(2)
    val windowStyle = captionChannelPacketData.readBits(3)
    val penStyle = captionChannelPacketData.readBits(3)

    cueInfoBuilder.defineWindow(
        visible,
        rowLock,
        columnLock,
        priority,
        relativePositioning,
        verticalAnchor,
        horizontalAnchor,
        rowCount,
        columnCount,
        anchorId,
        windowStyle,
        penStyle)
  }

  private fun getDisplayCues(): List<Cue> {
    val displayCueInfos = ArrayList<Cea708CueInfo>()
    for (i in 0 until NUM_WINDOWS) {
      if (!cueInfoBuilders[i].isEmpty && cueInfoBuilders[i].isVisible) {
        val cueInfo = cueInfoBuilders[i].build()
        if (cueInfo != null) {
          displayCueInfos.add(cueInfo)
        }
      }
    }
    displayCueInfos.sortWith(Cea708CueInfo.LEAST_IMPORTANT_FIRST)
    val displayCues = ArrayList<Cue>(displayCueInfos.size)
    for (i in displayCueInfos.indices) {
      displayCues.add(displayCueInfos[i].cue)
    }
    return displayCues
  }

  private fun resetCueBuilders() {
    for (i in 0 until NUM_WINDOWS) {
      cueInfoBuilders[i].reset()
    }
  }

  private class DtvCcPacket(val sequenceNumber: Int, val packetSize: Int) {
    val packetData: ByteArray = ByteArray(2 * packetSize - 1)
    var currentIndex: Int = 0
  }

  private class CueInfoBuilder {

    private val rolledUpCaptions: MutableList<SpannableString> = ArrayList()
    private val captionStringBuilder: SpannableStringBuilder = SpannableStringBuilder()

    var isDefined: Boolean = false
    var isVisible: Boolean = false
    var priority: Int = DEFAULT_PRIORITY
    var relativePositioning: Boolean = false
    var verticalAnchor: Int = 0
    var horizontalAnchor: Int = 0
    var anchorId: Int = 0
    var rowCount: Int = MAXIMUM_ROW_COUNT
    var rowLock: Boolean = true
    var justification: Int = JUSTIFICATION_LEFT
    var windowStyleId: Int = 0
    var penStyleId: Int = 0
    var windowFillColor: Int = COLOR_SOLID_BLACK

    private var italicsStartPosition: Int = C.POSITION_UNSET
    private var underlineStartPosition: Int = C.POSITION_UNSET
    private var foregroundColorStartPosition: Int = C.POSITION_UNSET
    private var foregroundColor: Int = COLOR_SOLID_WHITE
    private var backgroundColorStartPosition: Int = C.POSITION_UNSET
    private var backgroundColor: Int = COLOR_SOLID_BLACK
    private var row: Int = 0

    init {
      reset()
    }

    val isEmpty: Boolean
      get() = !isDefined || (rolledUpCaptions.isEmpty() && captionStringBuilder.length == 0)

    fun reset() {
      clear()

      isDefined = false
      isVisible = false
      priority = DEFAULT_PRIORITY
      relativePositioning = false
      verticalAnchor = 0
      horizontalAnchor = 0
      anchorId = 0
      rowCount = MAXIMUM_ROW_COUNT
      rowLock = true
      justification = JUSTIFICATION_LEFT
      windowStyleId = 0
      penStyleId = 0
      windowFillColor = COLOR_SOLID_BLACK

      foregroundColor = COLOR_SOLID_WHITE
      backgroundColor = COLOR_SOLID_BLACK
    }

    fun clear() {
      rolledUpCaptions.clear()
      captionStringBuilder.clear()
      italicsStartPosition = C.POSITION_UNSET
      underlineStartPosition = C.POSITION_UNSET
      foregroundColorStartPosition = C.POSITION_UNSET
      backgroundColorStartPosition = C.POSITION_UNSET
      row = 0
    }

    fun defineWindow(
        visible: Boolean,
        rowLock: Boolean,
        columnLock: Boolean,
        priority: Int,
        relativePositioning: Boolean,
        verticalAnchor: Int,
        horizontalAnchor: Int,
        rowCount: Int,
        columnCount: Int,
        anchorId: Int,
        windowStyleId: Int,
        penStyleId: Int
    ) {
      this.isDefined = true
      this.isVisible = visible
      this.rowLock = rowLock
      this.priority = priority
      this.relativePositioning = relativePositioning
      this.verticalAnchor = verticalAnchor
      this.horizontalAnchor = horizontalAnchor
      this.anchorId = anchorId

      if (this.rowCount != rowCount + 1) {
        this.rowCount = rowCount + 1

        while ((rowLock && (rolledUpCaptions.size >= this.rowCount)) ||
            (rolledUpCaptions.size >= MAXIMUM_ROW_COUNT)) {
          rolledUpCaptions.removeAt(0)
        }
      }

      if (windowStyleId != 0 && this.windowStyleId != windowStyleId) {
        this.windowStyleId = windowStyleId
        val windowStyleIdIndex = windowStyleId - 1
        setWindowAttributes(
            WINDOW_STYLE_FILL[windowStyleIdIndex],
            COLOR_TRANSPARENT,
            WINDOW_STYLE_WORD_WRAP[windowStyleIdIndex],
            BORDER_AND_EDGE_TYPE_NONE,
            WINDOW_STYLE_PRINT_DIRECTION[windowStyleIdIndex],
            WINDOW_STYLE_SCROLL_DIRECTION[windowStyleIdIndex],
            WINDOW_STYLE_JUSTIFICATION[windowStyleIdIndex])
      }

      if (penStyleId != 0 && this.penStyleId != penStyleId) {
        this.penStyleId = penStyleId
        val penStyleIdIndex = penStyleId - 1
        setPenAttributes(
            0,
            PEN_OFFSET_NORMAL,
            PEN_SIZE_STANDARD,
            false,
            false,
            PEN_STYLE_EDGE_TYPE[penStyleIdIndex],
            PEN_STYLE_FONT_STYLE[penStyleIdIndex])
        setPenColor(COLOR_SOLID_WHITE, PEN_STYLE_BACKGROUND[penStyleIdIndex], COLOR_SOLID_BLACK)
      }
    }

    fun setWindowAttributes(
        fillColor: Int,
        borderColor: Int,
        wordWrapToggle: Boolean,
        borderType: Int,
        printDirection: Int,
        scrollDirection: Int,
        justification: Int
    ) {
      this.windowFillColor = fillColor
      this.justification = justification
    }

    fun setPenAttributes(
        textTag: Int,
        offset: Int,
        penSize: Int,
        italicsToggle: Boolean,
        underlineToggle: Boolean,
        edgeType: Int,
        fontStyle: Int
    ) {
      if (italicsStartPosition != C.POSITION_UNSET) {
        if (!italicsToggle) {
          captionStringBuilder.setSpan(
              StyleSpan(Typeface.ITALIC),
              italicsStartPosition,
              captionStringBuilder.length,
              Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
          italicsStartPosition = C.POSITION_UNSET
        }
      } else if (italicsToggle) {
        italicsStartPosition = captionStringBuilder.length
      }

      if (underlineStartPosition != C.POSITION_UNSET) {
        if (!underlineToggle) {
          captionStringBuilder.setSpan(
              UnderlineSpan(),
              underlineStartPosition,
              captionStringBuilder.length,
              Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
          underlineStartPosition = C.POSITION_UNSET
        }
      } else if (underlineToggle) {
        underlineStartPosition = captionStringBuilder.length
      }
    }

    fun setPenColor(foregroundColor: Int, backgroundColor: Int, edgeColor: Int) {
      if (foregroundColorStartPosition != C.POSITION_UNSET) {
        if (this.foregroundColor != foregroundColor) {
          captionStringBuilder.setSpan(
              ForegroundColorSpan(this.foregroundColor),
              foregroundColorStartPosition,
              captionStringBuilder.length,
              Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
      }
      if (foregroundColor != COLOR_SOLID_WHITE) {
        foregroundColorStartPosition = captionStringBuilder.length
        this.foregroundColor = foregroundColor
      }

      if (backgroundColorStartPosition != C.POSITION_UNSET) {
        if (this.backgroundColor != backgroundColor) {
          captionStringBuilder.setSpan(
              BackgroundColorSpan(this.backgroundColor),
              backgroundColorStartPosition,
              captionStringBuilder.length,
              Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
      }
      if (backgroundColor != COLOR_SOLID_BLACK) {
        backgroundColorStartPosition = captionStringBuilder.length
        this.backgroundColor = backgroundColor
      }
    }

    fun setPenLocation(row: Int, column: Int) {
      if (this.row != row) {
        append('\n')
      }
      this.row = row
    }

    fun backspace() {
      val length = captionStringBuilder.length
      if (length > 0) {
        captionStringBuilder.delete(length - 1, length)
      }
    }

    fun append(text: Char) {
      if (text == '\n') {
        rolledUpCaptions.add(buildSpannableString())
        captionStringBuilder.clear()

        if (italicsStartPosition != C.POSITION_UNSET) {
          italicsStartPosition = 0
        }
        if (underlineStartPosition != C.POSITION_UNSET) {
          underlineStartPosition = 0
        }
        if (foregroundColorStartPosition != C.POSITION_UNSET) {
          foregroundColorStartPosition = 0
        }
        if (backgroundColorStartPosition != C.POSITION_UNSET) {
          backgroundColorStartPosition = 0
        }

        while ((rowLock && (rolledUpCaptions.size >= rowCount)) ||
            (rolledUpCaptions.size >= MAXIMUM_ROW_COUNT)) {
          rolledUpCaptions.removeAt(0)
        }
      } else {
        captionStringBuilder.append(text)
      }
    }

    fun buildSpannableString(): SpannableString {
      val spannableStringBuilder = SpannableStringBuilder(captionStringBuilder)
      val length = spannableStringBuilder.length

      if (length > 0) {
        if (italicsStartPosition != C.POSITION_UNSET) {
          spannableStringBuilder.setSpan(
              StyleSpan(Typeface.ITALIC),
              italicsStartPosition,
              length,
              Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        if (underlineStartPosition != C.POSITION_UNSET) {
          spannableStringBuilder.setSpan(
              UnderlineSpan(),
              underlineStartPosition,
              length,
              Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        if (foregroundColorStartPosition != C.POSITION_UNSET) {
          spannableStringBuilder.setSpan(
              ForegroundColorSpan(foregroundColor),
              foregroundColorStartPosition,
              length,
              Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        if (backgroundColorStartPosition != C.POSITION_UNSET) {
          spannableStringBuilder.setSpan(
              BackgroundColorSpan(backgroundColor),
              backgroundColorStartPosition,
              length,
              Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
      }

      return SpannableString(spannableStringBuilder)
    }

    fun build(): Cea708CueInfo? {
      if (isEmpty) {
        return null
      }

      val cueString = SpannableStringBuilder()

      for (i in 0 until rolledUpCaptions.size) {
        cueString.append(rolledUpCaptions[i])
        cueString.append('\n')
      }
      cueString.append(buildSpannableString())

      val alignment: Alignment = when (justification) {
        JUSTIFICATION_FULL, JUSTIFICATION_LEFT -> Alignment.ALIGN_NORMAL
        JUSTIFICATION_RIGHT -> Alignment.ALIGN_OPPOSITE
        JUSTIFICATION_CENTER -> Alignment.ALIGN_CENTER
        else -> throw IllegalArgumentException("Unexpected justification value: $justification")
      }

      var position: Float
      var line: Float
      if (relativePositioning) {
        position = horizontalAnchor.toFloat() / RELATIVE_CUE_SIZE
        line = verticalAnchor.toFloat() / RELATIVE_CUE_SIZE
      } else {
        position = horizontalAnchor.toFloat() / HORIZONTAL_SIZE
        line = verticalAnchor.toFloat() / VERTICAL_SIZE
      }
      position = (position * 0.9f) + 0.05f
      line = (line * 0.9f) + 0.05f

      val verticalAnchorType: Int = when (anchorId / 3) {
        0 -> Cue.ANCHOR_TYPE_START
        1 -> Cue.ANCHOR_TYPE_MIDDLE
        else -> Cue.ANCHOR_TYPE_END
      }

      val horizontalAnchorType: Int = when (anchorId % 3) {
        0 -> Cue.ANCHOR_TYPE_START
        1 -> Cue.ANCHOR_TYPE_MIDDLE
        else -> Cue.ANCHOR_TYPE_END
      }

      val windowColorSet = windowFillColor != COLOR_SOLID_BLACK

      return Cea708CueInfo(
          cueString,
          alignment,
          line,
          Cue.LINE_TYPE_FRACTION,
          verticalAnchorType,
          position,
          horizontalAnchorType,
          Cue.DIMEN_UNSET,
          windowColorSet,
          windowFillColor,
          priority)
    }

    companion object {
      private const val RELATIVE_CUE_SIZE = 99
      private const val VERTICAL_SIZE = 74
      private const val HORIZONTAL_SIZE = 209

      private const val DEFAULT_PRIORITY = 4

      private const val MAXIMUM_ROW_COUNT = 15

      private const val JUSTIFICATION_LEFT = 0
      private const val JUSTIFICATION_RIGHT = 1
      private const val JUSTIFICATION_CENTER = 2
      private const val JUSTIFICATION_FULL = 3

      private const val DIRECTION_LEFT_TO_RIGHT = 0
      private const val DIRECTION_RIGHT_TO_LEFT = 1
      private const val DIRECTION_TOP_TO_BOTTOM = 2
      private const val DIRECTION_BOTTOM_TO_TOP = 3

      private const val BORDER_AND_EDGE_TYPE_NONE = 0
      private const val BORDER_AND_EDGE_TYPE_UNIFORM = 3

      val COLOR_SOLID_WHITE = getArgbColorFromCeaColor(2, 2, 2, 0)
      val COLOR_SOLID_BLACK = getArgbColorFromCeaColor(0, 0, 0, 0)
      val COLOR_TRANSPARENT = getArgbColorFromCeaColor(0, 0, 0, 3)

      private const val PEN_SIZE_STANDARD = 1

      private const val PEN_FONT_STYLE_DEFAULT = 0
      private const val PEN_FONT_STYLE_MONOSPACED_WITH_SERIFS = 1
      private const val PEN_FONT_STYLE_PROPORTIONALLY_SPACED_WITH_SERIFS = 2
      private const val PEN_FONT_STYLE_MONOSPACED_WITHOUT_SERIFS = 3
      private const val PEN_FONT_STYLE_PROPORTIONALLY_SPACED_WITHOUT_SERIFS = 4

      private const val PEN_OFFSET_NORMAL = 1

      private val WINDOW_STYLE_JUSTIFICATION = intArrayOf(
          JUSTIFICATION_LEFT, JUSTIFICATION_LEFT, JUSTIFICATION_LEFT,
          JUSTIFICATION_LEFT, JUSTIFICATION_LEFT, JUSTIFICATION_CENTER,
          JUSTIFICATION_LEFT
      )
      private val WINDOW_STYLE_PRINT_DIRECTION = intArrayOf(
          DIRECTION_LEFT_TO_RIGHT, DIRECTION_LEFT_TO_RIGHT, DIRECTION_LEFT_TO_RIGHT,
          DIRECTION_LEFT_TO_RIGHT, DIRECTION_LEFT_TO_RIGHT, DIRECTION_LEFT_TO_RIGHT,
          DIRECTION_TOP_TO_BOTTOM
      )
      private val WINDOW_STYLE_SCROLL_DIRECTION = intArrayOf(
          DIRECTION_BOTTOM_TO_TOP, DIRECTION_BOTTOM_TO_TOP, DIRECTION_BOTTOM_TO_TOP,
          DIRECTION_BOTTOM_TO_TOP, DIRECTION_BOTTOM_TO_TOP, DIRECTION_BOTTOM_TO_TOP,
          DIRECTION_RIGHT_TO_LEFT
      )
      private val WINDOW_STYLE_WORD_WRAP = booleanArrayOf(false, false, false, true, true, true, false)
      private val WINDOW_STYLE_FILL = intArrayOf(
          COLOR_SOLID_BLACK,
          COLOR_TRANSPARENT,
          COLOR_SOLID_BLACK,
          COLOR_SOLID_BLACK,
          COLOR_TRANSPARENT,
          COLOR_SOLID_BLACK,
          COLOR_SOLID_BLACK
      )

      private val PEN_STYLE_FONT_STYLE = intArrayOf(
          PEN_FONT_STYLE_DEFAULT,
          PEN_FONT_STYLE_MONOSPACED_WITH_SERIFS,
          PEN_FONT_STYLE_PROPORTIONALLY_SPACED_WITH_SERIFS,
          PEN_FONT_STYLE_MONOSPACED_WITHOUT_SERIFS,
          PEN_FONT_STYLE_PROPORTIONALLY_SPACED_WITHOUT_SERIFS,
          PEN_FONT_STYLE_MONOSPACED_WITHOUT_SERIFS,
          PEN_FONT_STYLE_PROPORTIONALLY_SPACED_WITHOUT_SERIFS
      )
      private val PEN_STYLE_EDGE_TYPE = intArrayOf(
          BORDER_AND_EDGE_TYPE_NONE, BORDER_AND_EDGE_TYPE_NONE, BORDER_AND_EDGE_TYPE_NONE,
          BORDER_AND_EDGE_TYPE_NONE, BORDER_AND_EDGE_TYPE_NONE, BORDER_AND_EDGE_TYPE_UNIFORM,
          BORDER_AND_EDGE_TYPE_UNIFORM
      )
      private val PEN_STYLE_BACKGROUND = intArrayOf(
          COLOR_SOLID_BLACK,
          COLOR_SOLID_BLACK,
          COLOR_SOLID_BLACK,
          COLOR_SOLID_BLACK,
          COLOR_SOLID_BLACK,
          COLOR_TRANSPARENT,
          COLOR_TRANSPARENT
      )

      @JvmStatic
      fun getArgbColorFromCeaColor(red: Int, green: Int, blue: Int): Int {
        return getArgbColorFromCeaColor(red, green, blue, 0)
      }

      @JvmStatic
      fun getArgbColorFromCeaColor(red: Int, green: Int, blue: Int, opacity: Int): Int {
        checkIndex(red, 0, 4)
        checkIndex(green, 0, 4)
        checkIndex(blue, 0, 4)
        checkIndex(opacity, 0, 4)

        val alpha = when (opacity) {
          0, 1 -> 255
          2 -> 127
          3 -> 0
          else -> 255
        }

        return Color.argb(alpha, if (red > 1) 255 else 0, if (green > 1) 255 else 0, if (blue > 1) 255 else 0)
      }
    }
  }

  private class Cea708CueInfo(
      text: CharSequence,
      textAlignment: Alignment,
      line: Float,
      lineType: Int,
      lineAnchor: Int,
      position: Float,
      positionAnchor: Int,
      size: Float,
      windowColorSet: Boolean,
      windowColor: Int,
      val priority: Int
  ) {

    val cue: Cue

    init {
      val cueBuilder =
          Cue.Builder()
              .setText(text)
              .setTextAlignment(textAlignment)
              .setLine(line, lineType)
              .setLineAnchor(lineAnchor)
              .setPosition(position)
              .setPositionAnchor(positionAnchor)
              .setSize(size)
      if (windowColorSet) {
        cueBuilder.setWindowColor(windowColor)
      }
      this.cue = cueBuilder.build()
    }

    companion object {
      val LEAST_IMPORTANT_FIRST = Comparator<Cea708CueInfo> { thisInfo, thatInfo ->
        thatInfo.priority.compareTo(thisInfo.priority)
      }
    }
  }

  companion object {
    private const val TAG = "Cea708Decoder"

    private const val NUM_WINDOWS = 8

    private const val DTVCC_PACKET_DATA = 0x02
    private const val DTVCC_PACKET_START = 0x03
    private const val CC_VALID_FLAG = 0x04

    private const val GROUP_C0_END = 0x1F
    private const val GROUP_G0_END = 0x7F
    private const val GROUP_C1_END = 0x9F
    private const val GROUP_G1_END = 0xFF

    private const val GROUP_C2_END = 0x1F
    private const val GROUP_G2_END = 0x7F
    private const val GROUP_C3_END = 0x9F
    private const val GROUP_G3_END = 0xFF

    private const val COMMAND_NUL = 0x00
    private const val COMMAND_ETX = 0x03
    private const val COMMAND_BS = 0x08
    private const val COMMAND_FF = 0x0C
    private const val COMMAND_CR = 0x0D
    private const val COMMAND_HCR = 0x0E
    private const val COMMAND_EXT1 = 0x10
    private const val COMMAND_EXT1_START = 0x11
    private const val COMMAND_EXT1_END = 0x17
    private const val COMMAND_P16_START = 0x18
    private const val COMMAND_P16_END = 0x1F

    private const val COMMAND_CW0 = 0x80
    private const val COMMAND_CW1 = 0x81
    private const val COMMAND_CW2 = 0x82
    private const val COMMAND_CW3 = 0x83
    private const val COMMAND_CW4 = 0x84
    private const val COMMAND_CW5 = 0x85
    private const val COMMAND_CW6 = 0x86
    private const val COMMAND_CW7 = 0x87
    private const val COMMAND_CLW = 0x88
    private const val COMMAND_DSW = 0x89
    private const val COMMAND_HDW = 0x8A
    private const val COMMAND_TGW = 0x8B
    private const val COMMAND_DLW = 0x8C
    private const val COMMAND_DLY = 0x8D
    private const val COMMAND_DLC = 0x8E
    private const val COMMAND_RST = 0x8F
    private const val COMMAND_SPA = 0x90
    private const val COMMAND_SPC = 0x91
    private const val COMMAND_SPL = 0x92
    private const val COMMAND_SWA = 0x97
    private const val COMMAND_DF0 = 0x98
    private const val COMMAND_DF1 = 0x99
    private const val COMMAND_DF2 = 0x9A
    private const val COMMAND_DF3 = 0x9B
    private const val COMMAND_DF4 = 0x9C
    private const val COMMAND_DF5 = 0x9D
    private const val COMMAND_DF6 = 0x9E
    private const val COMMAND_DF7 = 0x9F

    private const val CHARACTER_MN = 0x7F

    private const val CHARACTER_TSP = 0x20
    private const val CHARACTER_NBTSP = 0x21
    private const val CHARACTER_ELLIPSIS = 0x25
    private const val CHARACTER_BIG_CARONS = 0x2A
    private const val CHARACTER_BIG_OE = 0x2C
    private const val CHARACTER_SOLID_BLOCK = 0x30
    private const val CHARACTER_OPEN_SINGLE_QUOTE = 0x31
    private const val CHARACTER_CLOSE_SINGLE_QUOTE = 0x32
    private const val CHARACTER_OPEN_DOUBLE_QUOTE = 0x33
    private const val CHARACTER_CLOSE_DOUBLE_QUOTE = 0x34
    private const val CHARACTER_BOLD_BULLET = 0x35
    private const val CHARACTER_TM = 0x39
    private const val CHARACTER_SMALL_CARONS = 0x3A
    private const val CHARACTER_SMALL_OE = 0x3C
    private const val CHARACTER_SM = 0x3D
    private const val CHARACTER_DIAERESIS_Y = 0x3F
    private const val CHARACTER_ONE_EIGHTH = 0x76
    private const val CHARACTER_THREE_EIGHTHS = 0x77
    private const val CHARACTER_FIVE_EIGHTHS = 0x78
    private const val CHARACTER_SEVEN_EIGHTHS = 0x79
    private const val CHARACTER_VERTICAL_BORDER = 0x7A
    private const val CHARACTER_UPPER_RIGHT_BORDER = 0x7B
    private const val CHARACTER_LOWER_LEFT_BORDER = 0x7C
    private const val CHARACTER_HORIZONTAL_BORDER = 0x7D
    private const val CHARACTER_LOWER_RIGHT_BORDER = 0x7E
    private const val CHARACTER_UPPER_LEFT_BORDER = 0x7F
  }
}
