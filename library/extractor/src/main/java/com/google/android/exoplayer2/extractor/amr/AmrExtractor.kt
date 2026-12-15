/*
 * Copyright (C) 2018 The Android Open Source Project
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
package com.google.android.exoplayer2.extractor.amr

import androidx.annotation.IntDef
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.ParserException
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.extractor.ConstantBitrateSeekMap
import com.google.android.exoplayer2.extractor.Extractor
import com.google.android.exoplayer2.extractor.ExtractorInput
import com.google.android.exoplayer2.extractor.ExtractorOutput
import com.google.android.exoplayer2.extractor.ExtractorsFactory
import com.google.android.exoplayer2.extractor.PositionHolder
import com.google.android.exoplayer2.extractor.SeekMap
import com.google.android.exoplayer2.extractor.TrackOutput
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.Util
import java.io.EOFException
import java.io.IOException
import org.checkerframework.checker.nullness.qual.EnsuresNonNull
import org.checkerframework.checker.nullness.qual.MonotonicNonNull
import org.checkerframework.checker.nullness.qual.RequiresNonNull

/**
 * Extracts data from the AMR containers format (either AMR or AMR-WB). This follows RFC-4867,
 * section 5.
 *
 * <p>This extractor only supports single-channel AMR container formats.
 */
class AmrExtractor @JvmOverloads constructor(flags: @Flags Int = 0) : Extractor {

  /**
   * Flags controlling the behavior of the extractor. Possible flag values are [ ]
   * [FLAG_ENABLE_CONSTANT_BITRATE_SEEKING] and [FLAG_ENABLE_CONSTANT_BITRATE_SEEKING_ALWAYS].
   */
  @MustBeDocumented
  @Retention(AnnotationRetention.SOURCE)
  @Target(AnnotationTarget.TYPE)
  @IntDef(
    flag = true,
    value = [FLAG_ENABLE_CONSTANT_BITRATE_SEEKING, FLAG_ENABLE_CONSTANT_BITRATE_SEEKING_ALWAYS],
  )
  annotation class Flags

  private val scratch = ByteArray(1)
  private val flags: Int = if ((flags and FLAG_ENABLE_CONSTANT_BITRATE_SEEKING_ALWAYS) != 0) {
    flags or FLAG_ENABLE_CONSTANT_BITRATE_SEEKING
  } else {
    flags
  }

  private var isWideBand = false
  private var currentSampleTimeUs: Long = 0
  private var currentSampleSize = 0
  private var currentSampleBytesRemaining = 0
  private var hasOutputSeekMap = false
  private var firstSamplePosition: Long = 0
  private var firstSampleSize = C.LENGTH_UNSET
  private var numSamplesWithSameSize = 0
  private var timeOffsetUs: Long = 0

  private var extractorOutput: @MonotonicNonNull ExtractorOutput? = null
  private var trackOutput: @MonotonicNonNull TrackOutput? = null
  private var seekMap: @MonotonicNonNull SeekMap? = null
  private var hasOutputFormat = false

  // Extractor implementation.

  @Throws(IOException::class)
  override fun sniff(input: ExtractorInput?): Boolean {
    return readAmrHeader(input!!)
  }

  override fun init(output: ExtractorOutput?) {
    val nonNullOutput = output!!
    extractorOutput = nonNullOutput
    trackOutput = nonNullOutput.track(/* id= */ 0, C.TRACK_TYPE_AUDIO)
    nonNullOutput.endTracks()
  }

  @Throws(IOException::class)
  override fun read(input: ExtractorInput?, seekPosition: PositionHolder?): Int {
    assertInitialized()
    val nonNullInput = input!!
    if (nonNullInput.position == 0L) {
      if (!readAmrHeader(nonNullInput)) {
        throw ParserException.createForMalformedContainer(
          "Could not find AMR header.", /* cause= */ null
        )
      }
    }
    maybeOutputFormat()
    val sampleReadResult = readSample(nonNullInput)
    maybeOutputSeekMap(nonNullInput.length, sampleReadResult)
    return sampleReadResult
  }

  override fun seek(position: Long, timeUs: Long) {
    currentSampleTimeUs = 0
    currentSampleSize = 0
    currentSampleBytesRemaining = 0
    val seekMap = seekMap
    timeOffsetUs = if (position != 0L && seekMap is ConstantBitrateSeekMap) {
      seekMap.getTimeUsAtPosition(position)
    } else {
      0
    }
  }

  override fun release() {
    // Do nothing
  }

  // Internal methods.

  /**
   * Peeks the AMR header from the beginning of the input, and consumes it if it exists.
   *
   * @param input The [ExtractorInput] from which data should be peeked/read.
   * @return Whether the AMR header has been read.
   */
  @Throws(IOException::class)
  private fun readAmrHeader(input: ExtractorInput): Boolean {
    if (peekAmrSignature(input, amrSignatureNb)) {
      isWideBand = false
      input.skipFully(amrSignatureNb.size)
      return true
    } else if (peekAmrSignature(input, amrSignatureWb)) {
      isWideBand = true
      input.skipFully(amrSignatureWb.size)
      return true
    }
    return false
  }

  @RequiresNonNull("trackOutput")
  private fun maybeOutputFormat() {
    if (!hasOutputFormat) {
      hasOutputFormat = true
      val mimeType = if (isWideBand) MimeTypes.AUDIO_AMR_WB else MimeTypes.AUDIO_AMR_NB
      val sampleRate = if (isWideBand) SAMPLE_RATE_WB else SAMPLE_RATE_NB
      trackOutput!!.format(
        Format.Builder()
          .setSampleMimeType(mimeType)
          .setMaxInputSize(MAX_FRAME_SIZE_BYTES)
          .setChannelCount(1)
          .setSampleRate(sampleRate)
          .build()
      )
    }
  }

  @RequiresNonNull("trackOutput")
  @Throws(IOException::class)
  private fun readSample(extractorInput: ExtractorInput): Int {
    if (currentSampleBytesRemaining == 0) {
      currentSampleSize = try {
        peekNextSampleSize(extractorInput)
      } catch (e: EOFException) {
        return Extractor.RESULT_END_OF_INPUT
      }
      currentSampleBytesRemaining = currentSampleSize
      if (firstSampleSize == C.LENGTH_UNSET) {
        firstSamplePosition = extractorInput.position
        firstSampleSize = currentSampleSize
      }
      if (firstSampleSize == currentSampleSize) {
        numSamplesWithSameSize++
      }
    }

    val bytesAppended =
      trackOutput!!.sampleData(
        extractorInput, currentSampleBytesRemaining, /* allowEndOfInput= */ true
      )
    if (bytesAppended == C.RESULT_END_OF_INPUT) {
      return Extractor.RESULT_END_OF_INPUT
    }
    currentSampleBytesRemaining -= bytesAppended
    if (currentSampleBytesRemaining > 0) {
      return Extractor.RESULT_CONTINUE
    }

    trackOutput!!.sampleMetadata(
      timeOffsetUs + currentSampleTimeUs,
      C.BUFFER_FLAG_KEY_FRAME,
      currentSampleSize,
      /* offset= */ 0,
      /* cryptoData= */ null
    )
    currentSampleTimeUs += SAMPLE_TIME_PER_FRAME_US
    return Extractor.RESULT_CONTINUE
  }

  @Throws(IOException::class)
  private fun peekNextSampleSize(extractorInput: ExtractorInput): Int {
    extractorInput.resetPeekPosition()
    extractorInput.peekFully(scratch, /* offset= */ 0, /* length= */ 1)

    val frameHeader = scratch[0]
    if ((frameHeader.toInt() and 0x83) > 0) {
      // The padding bits are at bit-1 positions in the following pattern: 1000 0011
      // Padding bits must be 0.
      throw ParserException.createForMalformedContainer(
        "Invalid padding bits for frame header $frameHeader", /* cause= */ null
      )
    }

    val frameType = (frameHeader.toInt() shr 3) and 0x0f
    return getFrameSizeInBytes(frameType)
  }

  @Throws(ParserException::class)
  private fun getFrameSizeInBytes(frameType: Int): Int {
    if (!isValidFrameType(frameType)) {
      throw ParserException.createForMalformedContainer(
        "Illegal AMR " + (if (isWideBand) "WB" else "NB") + " frame type " + frameType,
        /* cause= */ null
      )
    }

    return if (isWideBand) frameSizeBytesByTypeWb[frameType] else frameSizeBytesByTypeNb[frameType]
  }

  private fun isValidFrameType(frameType: Int): Boolean {
    return frameType in 0..15 &&
      (isWideBandValidFrameType(frameType) || isNarrowBandValidFrameType(frameType))
  }

  private fun isWideBandValidFrameType(frameType: Int): Boolean {
    // For wide band, type 10-13 are for future use.
    return isWideBand && (frameType < 10 || frameType > 13)
  }

  private fun isNarrowBandValidFrameType(frameType: Int): Boolean {
    // For narrow band, type 12-14 are for future use.
    return !isWideBand && (frameType < 12 || frameType > 14)
  }

  @RequiresNonNull("extractorOutput")
  private fun maybeOutputSeekMap(inputLength: Long, sampleReadResult: Int) {
    if (hasOutputSeekMap) {
      return
    }

    if ((flags and FLAG_ENABLE_CONSTANT_BITRATE_SEEKING) == 0 ||
      inputLength == C.LENGTH_UNSET.toLong() ||
      (firstSampleSize != C.LENGTH_UNSET && firstSampleSize != currentSampleSize)
    ) {
      val seekMap: SeekMap = SeekMap.Unseekable(C.TIME_UNSET)
      this.seekMap = seekMap
      extractorOutput!!.seekMap(seekMap)
      hasOutputSeekMap = true
    } else if (numSamplesWithSameSize >= NUM_SAME_SIZE_CONSTANT_BIT_RATE_THRESHOLD ||
      sampleReadResult == Extractor.RESULT_END_OF_INPUT
    ) {
      val seekMap: SeekMap =
        getConstantBitrateSeekMap(
          inputLength, (flags and FLAG_ENABLE_CONSTANT_BITRATE_SEEKING_ALWAYS) != 0
        )
      this.seekMap = seekMap
      extractorOutput!!.seekMap(seekMap)
      hasOutputSeekMap = true
    }
  }

  private fun getConstantBitrateSeekMap(
    inputLength: Long,
    allowSeeksIfLengthUnknown: Boolean
  ): SeekMap {
    val bitrate = getBitrateFromFrameSize(firstSampleSize, SAMPLE_TIME_PER_FRAME_US.toLong())
    return ConstantBitrateSeekMap(
      inputLength, firstSamplePosition, bitrate, firstSampleSize, allowSeeksIfLengthUnknown
    )
  }

  @EnsuresNonNull("extractorOutput", "trackOutput")
  private fun assertInitialized() {
    Assertions.checkStateNotNull(trackOutput)
    Util.castNonNull(extractorOutput)
  }

  companion object {
    /** Factory for [AmrExtractor] instances. */
    @JvmField
    val FACTORY: ExtractorsFactory = object : ExtractorsFactory {
      override fun createExtractors(): Array<Extractor?> = arrayOf(AmrExtractor())
    }

    /**
     * Flag to force enable seeking using a constant bitrate assumption in cases where seeking would
     * otherwise not be possible.
     */
    const val FLAG_ENABLE_CONSTANT_BITRATE_SEEKING = 1

    /**
     * Like [FLAG_ENABLE_CONSTANT_BITRATE_SEEKING], except that seeking is also enabled in cases where
     * the content length (and hence the duration of the media) is unknown. Application code should
     * ensure that requested seek positions are valid when using this flag, or be ready to handle
     * playback failures reported through [Player.Listener.onPlayerError] with
     * [PlaybackException.errorCode] set to
     * [PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE].
     *
     * <p>If this flag is set, then the behavior enabled by [FLAG_ENABLE_CONSTANT_BITRATE_SEEKING] is
     * implicitly enabled as well.
     */
    const val FLAG_ENABLE_CONSTANT_BITRATE_SEEKING_ALWAYS = 1 shl 1

    /**
     * The frame size in bytes, including header (1 byte), for each of the 16 frame types for AMR
     * narrow band.
     */
    private val frameSizeBytesByTypeNb = intArrayOf(
      13,
      14,
      16,
      18,
      20,
      21,
      27,
      32,
      6, // AMR SID
      7, // GSM-EFR SID
      6, // TDMA-EFR SID
      6, // PDC-EFR SID
      1, // Future use
      1, // Future use
      1, // Future use
      1 // No data
    )

    /**
     * The frame size in bytes, including header (1 byte), for each of the 16 frame types for AMR wide
     * band.
     */
    private val frameSizeBytesByTypeWb = intArrayOf(
      18,
      24,
      33,
      37,
      41,
      47,
      51,
      59,
      61,
      6, // AMR-WB SID
      1, // Future use
      1, // Future use
      1, // Future use
      1, // Future use
      1, // speech lost
      1 // No data
    )

    private val amrSignatureNb = Util.getUtf8Bytes("#!AMR\n")
    private val amrSignatureWb = Util.getUtf8Bytes("#!AMR-WB\n")

    /** Theoretical maximum frame size for a AMR frame. */
    private val MAX_FRAME_SIZE_BYTES = frameSizeBytesByTypeWb[8]

    /**
     * The required number of samples in the stream with same sample size to classify the stream as a
     * constant-bitrate-stream.
     */
    private const val NUM_SAME_SIZE_CONSTANT_BIT_RATE_THRESHOLD = 20

    private const val SAMPLE_RATE_WB = 16_000
    private const val SAMPLE_RATE_NB = 8_000
    private const val SAMPLE_TIME_PER_FRAME_US = 20_000

    @JvmStatic
    fun frameSizeBytesByTypeNb(frameType: Int): Int {
      return frameSizeBytesByTypeNb[frameType]
    }

    @JvmStatic
    fun frameSizeBytesByTypeWb(frameType: Int): Int {
      return frameSizeBytesByTypeWb[frameType]
    }

    @JvmStatic
    fun amrSignatureNb(): ByteArray {
      return amrSignatureNb.copyOf(amrSignatureNb.size)
    }

    @JvmStatic
    fun amrSignatureWb(): ByteArray {
      return amrSignatureWb.copyOf(amrSignatureWb.size)
    }

    /** Peeks from the beginning of the input to see if the given AMR signature exists. */
    @Throws(IOException::class)
    private fun peekAmrSignature(input: ExtractorInput, amrSignature: ByteArray): Boolean {
      input.resetPeekPosition()
      val header = ByteArray(amrSignature.size)
      input.peekFully(header, 0, amrSignature.size)
      return header.contentEquals(amrSignature)
    }

    /**
     * Returns the stream bitrate, given a frame size and the duration of that frame in microseconds.
     *
     * @param frameSize The size of each frame in the stream.
     * @param durationUsPerFrame The duration of the given frame in microseconds.
     * @return The stream bitrate.
     */
    private fun getBitrateFromFrameSize(frameSize: Int, durationUsPerFrame: Long): Int {
      return ((frameSize * C.BITS_PER_BYTE.toLong() * C.MICROS_PER_SECOND) / durationUsPerFrame).toInt()
    }
  }
}
