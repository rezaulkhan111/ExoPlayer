/*
 * Copyright 2022 The Android Open Source Project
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
package com.google.android.exoplayer2.extractor.avi

import androidx.annotation.IntDef
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.ParserException
import com.google.android.exoplayer2.extractor.DummyExtractorOutput
import com.google.android.exoplayer2.extractor.Extractor
import com.google.android.exoplayer2.extractor.ExtractorInput
import com.google.android.exoplayer2.extractor.ExtractorOutput
import com.google.android.exoplayer2.extractor.PositionHolder
import com.google.android.exoplayer2.extractor.SeekMap
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.ParsableByteArray
import java.io.IOException
import java.util.ArrayList
import org.checkerframework.checker.nullness.qual.MonotonicNonNull

/**
 * Extracts data from the AVI container format.
 *
 * <p>Spec: https://docs.microsoft.com/en-us/windows/win32/directshow/avi-riff-file-reference.
 */
class AviExtractor : Extractor {

  /** Parser states. */
  @MustBeDocumented
  @Retention(AnnotationRetention.SOURCE)
  @Target(AnnotationTarget.TYPE)
  @IntDef(
    STATE_SKIPPING_TO_HDRL,
    STATE_READING_HDRL_HEADER,
    STATE_READING_HDRL_BODY,
    STATE_FINDING_MOVI_HEADER,
    STATE_FINDING_IDX1_HEADER,
    STATE_READING_IDX1_BODY,
    STATE_READING_SAMPLES,
  )
  private annotation class State

  private val scratch = ParsableByteArray(/* limit= */ 12)
  private val chunkHeaderHolder = ChunkHeaderHolder()

  private var state = STATE_SKIPPING_TO_HDRL
  private var extractorOutput: ExtractorOutput = DummyExtractorOutput()
  private var aviHeader: @MonotonicNonNull AviMainHeaderChunk? = null
  private var durationUs: Long = C.TIME_UNSET
  private var chunkReaders: Array<ChunkReader> = arrayOf()

  private var pendingReposition: Long = C.POSITION_UNSET.toLong()
  private var currentChunkReader: ChunkReader? = null
  private var hdrlSize: Int = C.LENGTH_UNSET
  private var moviStart: Long = C.POSITION_UNSET.toLong()
  private var moviEnd: Long = C.POSITION_UNSET.toLong()
  private var idx1BodySize = 0
  private var seekMapHasBeenOutput = false

  // Extractor implementation.

  override fun init(output: ExtractorOutput?) {
    state = STATE_SKIPPING_TO_HDRL
    extractorOutput = output!!
    pendingReposition = C.POSITION_UNSET.toLong()
  }

  @Throws(IOException::class)
  override fun sniff(input: ExtractorInput?): Boolean {
    val nonNullInput = input!!
    nonNullInput.peekFully(scratch.data, /* offset= */ 0, /* length= */ 12)
    scratch.setPosition(0)
    if (scratch.readLittleEndianInt() != FOURCC_RIFF) {
      return false
    }
    scratch.skipBytes(4) // Skip the RIFF chunk length.
    return scratch.readLittleEndianInt() == FOURCC_AVI_
  }

  @Throws(IOException::class)
  override fun read(input: ExtractorInput?, seekPosition: PositionHolder?): Int {
    val nonNullInput = input!!
    val nonNullSeekPosition = seekPosition!!
    if (resolvePendingReposition(nonNullInput, nonNullSeekPosition)) {
      return Extractor.RESULT_SEEK
    }
    return when (state) {
      STATE_SKIPPING_TO_HDRL -> {
        if (sniff(nonNullInput)) {
          nonNullInput.skipFully(/* length= */ 12)
        } else {
          throw ParserException.createForMalformedContainer(
            /* message= */ "AVI Header List not found", /* cause= */ null
          )
        }
        state = STATE_READING_HDRL_HEADER
        Extractor.RESULT_CONTINUE
      }

      STATE_READING_HDRL_HEADER -> {
        nonNullInput.readFully(scratch.data, /* offset= */ 0, /* length= */ 12)
        scratch.setPosition(0)
        chunkHeaderHolder.populateWithListHeaderFrom(scratch)
        if (chunkHeaderHolder.listType != FOURCC_hdrl) {
          throw ParserException.createForMalformedContainer(
            /* message= */ "hdrl expected, found: " + chunkHeaderHolder.listType,
            /* cause= */ null
          )
        }
        hdrlSize = chunkHeaderHolder.size
        state = STATE_READING_HDRL_BODY
        Extractor.RESULT_CONTINUE
      }

      STATE_READING_HDRL_BODY -> {
        val bytesToRead = hdrlSize - 4
        val hdrlBody = ParsableByteArray(bytesToRead)
        nonNullInput.readFully(hdrlBody.data, /* offset= */ 0, bytesToRead)
        parseHdrlBody(hdrlBody)
        state = STATE_FINDING_MOVI_HEADER
        Extractor.RESULT_CONTINUE
      }

      STATE_FINDING_MOVI_HEADER -> {
        if (moviStart != C.POSITION_UNSET.toLong() && nonNullInput.position != moviStart) {
          pendingReposition = moviStart
          return Extractor.RESULT_CONTINUE
        }
        nonNullInput.peekFully(scratch.data, /* offset= */ 0, /* length= */ 12)
        nonNullInput.resetPeekPosition()
        scratch.setPosition(0)
        chunkHeaderHolder.populateFrom(scratch)
        val listType = scratch.readLittleEndianInt()
        if (chunkHeaderHolder.chunkType == FOURCC_RIFF) {
          nonNullInput.skipFully(12)
          return Extractor.RESULT_CONTINUE
        }
        if (chunkHeaderHolder.chunkType != FOURCC_LIST || listType != FOURCC_movi) {
          pendingReposition = nonNullInput.position + chunkHeaderHolder.size + 8
          return Extractor.RESULT_CONTINUE
        }
        moviStart = nonNullInput.position
        moviEnd = moviStart + chunkHeaderHolder.size + 8
        if (!seekMapHasBeenOutput) {
          if (Assertions.checkNotNull(aviHeader)!!.hasIndex()) {
            state = STATE_FINDING_IDX1_HEADER
            pendingReposition = moviEnd
            return Extractor.RESULT_CONTINUE
          } else {
            extractorOutput.seekMap(SeekMap.Unseekable(durationUs))
            seekMapHasBeenOutput = true
          }
        }
        pendingReposition = nonNullInput.position + 12
        state = STATE_READING_SAMPLES
        Extractor.RESULT_CONTINUE
      }

      STATE_FINDING_IDX1_HEADER -> {
        nonNullInput.readFully(scratch.data, /* offset= */ 0, /* length= */ 8)
        scratch.setPosition(0)
        val idx1Fourcc = scratch.readLittleEndianInt()
        val boxSize = scratch.readLittleEndianInt()
        if (idx1Fourcc == FOURCC_idx1) {
          state = STATE_READING_IDX1_BODY
          idx1BodySize = boxSize
        } else {
          pendingReposition = nonNullInput.position + boxSize
        }
        Extractor.RESULT_CONTINUE
      }

      STATE_READING_IDX1_BODY -> {
        val idx1Body = ParsableByteArray(idx1BodySize)
        nonNullInput.readFully(idx1Body.data, /* offset= */ 0, /* length= */ idx1BodySize)
        parseIdx1Body(idx1Body)
        state = STATE_READING_SAMPLES
        pendingReposition = moviStart
        Extractor.RESULT_CONTINUE
      }

      STATE_READING_SAMPLES -> readMoviChunks(nonNullInput)
      else -> throw AssertionError()
    }
  }

  override fun seek(position: Long, timeUs: Long) {
    pendingReposition = C.POSITION_UNSET.toLong()
    currentChunkReader = null
    for (chunkReader in chunkReaders) {
      chunkReader.seekToPosition(position)
    }
    if (position == 0L) {
      if (chunkReaders.isEmpty()) {
        state = STATE_SKIPPING_TO_HDRL
      } else {
        state = STATE_FINDING_MOVI_HEADER
      }
      return
    }
    state = STATE_READING_SAMPLES
  }

  override fun release() {
    // Nothing to release.
  }

  // Internal methods.

  @Throws(IOException::class)
  private fun resolvePendingReposition(input: ExtractorInput, seekPosition: PositionHolder): Boolean {
    var needSeek = false
    if (pendingReposition != C.POSITION_UNSET.toLong()) {
      val currentPosition = input.position
      if (pendingReposition < currentPosition ||
        pendingReposition > currentPosition + RELOAD_MINIMUM_SEEK_DISTANCE
      ) {
        seekPosition.position = pendingReposition
        needSeek = true
      } else {
        input.skipFully((pendingReposition - currentPosition).toInt())
      }
    }
    pendingReposition = C.POSITION_UNSET.toLong()
    return needSeek
  }

  @Throws(IOException::class)
  private fun parseHdrlBody(hrdlBody: ParsableByteArray) {
    val headerList = ListChunk.parseFrom(FOURCC_hdrl, hrdlBody)
    if (headerList.getType() != FOURCC_hdrl) {
      throw ParserException.createForMalformedContainer(
        /* message= */ "Unexpected header list type " + headerList.getType(), /* cause= */ null
      )
    }
    val aviHeader = headerList.getChild(AviMainHeaderChunk::class.java)
      ?: throw ParserException.createForMalformedContainer(
        /* message= */ "AviHeader not found", /* cause= */ null
      )
    this.aviHeader = aviHeader
    durationUs = aviHeader.totalFrames * aviHeader.frameDurationUs.toLong()
    val chunkReaderList = ArrayList<ChunkReader>()
    var streamId = 0
    for (aviChunk in headerList.children) {
      if (aviChunk.getType() == FOURCC_strl) {
        val streamList = aviChunk as ListChunk
        val chunkReader = processStreamList(streamList, streamId++)
        if (chunkReader != null) {
          chunkReaderList.add(chunkReader)
        }
      }
    }
    chunkReaders = chunkReaderList.toTypedArray()
    extractorOutput.endTracks()
  }

  private fun parseIdx1Body(body: ParsableByteArray) {
    val seekOffset = peekSeekOffset(body)
    while (body.bytesLeft() >= 16) {
      val chunkId = body.readLittleEndianInt()
      val flags = body.readLittleEndianInt()
      val offset = body.readLittleEndianInt() + seekOffset
      body.readLittleEndianInt() // We ignore the size.
      val chunkReader = getChunkReader(chunkId) ?: continue
      if ((flags and AVIIF_KEYFRAME) == AVIIF_KEYFRAME) {
        chunkReader.appendKeyFrameToIndex(offset)
      }
      chunkReader.incrementIndexChunkCount()
    }
    for (chunkReader in chunkReaders) {
      chunkReader.compactIndex()
    }
    seekMapHasBeenOutput = true
    extractorOutput.seekMap(AviSeekMap(durationUs))
  }

  private fun peekSeekOffset(idx1Body: ParsableByteArray): Long {
    if (idx1Body.bytesLeft() < 16) {
      return 0
    }
    val startingPosition = idx1Body.getPosition()
    idx1Body.skipBytes(8)
    val offset = idx1Body.readLittleEndianInt()

    val seekOffset = if (offset > moviStart) 0L else moviStart + 8
    idx1Body.setPosition(startingPosition)
    return seekOffset
  }

  private fun getChunkReader(chunkId: Int): ChunkReader? {
    for (chunkReader in chunkReaders) {
      if (chunkReader.handlesChunkId(chunkId)) {
        return chunkReader
      }
    }
    return null
  }

  @Throws(IOException::class)
  private fun readMoviChunks(input: ExtractorInput): Int {
    if (input.position >= moviEnd) {
      return C.RESULT_END_OF_INPUT
    }
    val currentChunkReader = currentChunkReader
    if (currentChunkReader != null) {
      if (currentChunkReader.onChunkData(input)) {
        this.currentChunkReader = null
      }
    } else {
      alignInputToEvenPosition(input)
      input.peekFully(scratch.data, /* offset= */ 0, 12)
      scratch.setPosition(0)
      val chunkType = scratch.readLittleEndianInt()
      if (chunkType == FOURCC_LIST) {
        scratch.setPosition(8)
        val listType = scratch.readLittleEndianInt()
        input.skipFully(if (listType == FOURCC_movi) 12 else 8)
        input.resetPeekPosition()
        return Extractor.RESULT_CONTINUE
      }
      val size = scratch.readLittleEndianInt()
      if (chunkType == FOURCC_JUNK) {
        pendingReposition = input.position + size + 8
        return Extractor.RESULT_CONTINUE
      }
      input.skipFully(8)
      input.resetPeekPosition()
      val chunkReader = getChunkReader(chunkType)
      if (chunkReader == null) {
        pendingReposition = input.position + size
        return Extractor.RESULT_CONTINUE
      } else {
        chunkReader.onChunkStart(size)
        this.currentChunkReader = chunkReader
      }
    }
    return Extractor.RESULT_CONTINUE
  }

  private fun processStreamList(streamList: ListChunk, streamId: Int): ChunkReader? {
    val aviStreamHeaderChunk = streamList.getChild(AviStreamHeaderChunk::class.java)
    val streamFormatChunk = streamList.getChild(StreamFormatChunk::class.java)
    if (aviStreamHeaderChunk == null) {
      Log.w(TAG, "Missing Stream Header")
      return null
    }
    if (streamFormatChunk == null) {
      Log.w(TAG, "Missing Stream Format")
      return null
    }
    val durationUs = aviStreamHeaderChunk.durationUs
    val streamFormat = streamFormatChunk.format
    val builder = streamFormat.buildUpon()
    builder.setId(streamId)
    val suggestedBufferSize = aviStreamHeaderChunk.suggestedBufferSize
    if (suggestedBufferSize != 0) {
      builder.setMaxInputSize(suggestedBufferSize)
    }
    val streamName = streamList.getChild(StreamNameChunk::class.java)
    if (streamName != null) {
      builder.setLabel(streamName.name)
    }
    val trackType = MimeTypes.getTrackType(streamFormat.sampleMimeType)
    return if (trackType == C.TRACK_TYPE_AUDIO || trackType == C.TRACK_TYPE_VIDEO) {
      val trackOutput = extractorOutput.track(streamId, trackType)!!
      trackOutput.format(builder.build())
      val chunkReader =
        ChunkReader(
          streamId, trackType, durationUs, aviStreamHeaderChunk.length, trackOutput
        )
      this.durationUs = durationUs
      chunkReader
    } else {
      null
    }
  }

  // Internal classes.

  private inner class AviSeekMap(private val durationUs: Long) : SeekMap {

    override fun isSeekable(): Boolean {
      return true
    }

    override fun getDurationUs(): Long {
      return durationUs
    }

    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
      val firstChunkReader = chunkReaders[0]
      var result = firstChunkReader.getSeekPoints(timeUs)
      for (i in 1 until chunkReaders.size) {
        val seekPoints = chunkReaders[i].getSeekPoints(timeUs)
        if (seekPoints.first!!.position < result.first!!.position) {
          result = seekPoints
        }
      }
      return result
    }
  }

  private class ChunkHeaderHolder {
    @JvmField var chunkType = 0
    @JvmField var size = 0
    @JvmField var listType = 0

    @Throws(ParserException::class)
    fun populateWithListHeaderFrom(headerBytes: ParsableByteArray) {
      populateFrom(headerBytes)
      if (chunkType != FOURCC_LIST) {
        throw ParserException.createForMalformedContainer(
          /* message= */ "LIST expected, found: " + chunkType, /* cause= */ null
        )
      }
      listType = headerBytes.readLittleEndianInt()
    }

    fun populateFrom(headerBytes: ParsableByteArray) {
      chunkType = headerBytes.readLittleEndianInt()
      size = headerBytes.readLittleEndianInt()
      listType = 0
    }
  }

  companion object {
    private const val TAG = "AviExtractor"

    const val FOURCC_RIFF = 0x46464952
    const val FOURCC_AVI_ = 0x20495641 // AVI<space>
    const val FOURCC_LIST = 0x5453494c

    @Suppress("PropertyName")
    const val FOURCC_avih = 0x68697661

    @Suppress("PropertyName")
    const val FOURCC_hdrl = 0x6c726468

    @Suppress("PropertyName")
    const val FOURCC_strl = 0x6c727473

    @Suppress("PropertyName")
    const val FOURCC_movi = 0x69766f6d

    @Suppress("PropertyName")
    const val FOURCC_idx1 = 0x31786469

    const val FOURCC_JUNK = 0x4b4e554a

    @Suppress("PropertyName")
    const val FOURCC_strf = 0x66727473

    @Suppress("PropertyName")
    const val FOURCC_strn = 0x6e727473

    @Suppress("PropertyName")
    const val FOURCC_strh = 0x68727473

    @Suppress("PropertyName")
    const val FOURCC_auds = 0x73647561

    @Suppress("PropertyName")
    const val FOURCC_txts = 0x73747874

    @Suppress("PropertyName")
    const val FOURCC_vids = 0x73646976

    private const val STATE_SKIPPING_TO_HDRL = 0
    private const val STATE_READING_HDRL_HEADER = 1
    private const val STATE_READING_HDRL_BODY = 2
    private const val STATE_FINDING_MOVI_HEADER = 3
    private const val STATE_FINDING_IDX1_HEADER = 4
    private const val STATE_READING_IDX1_BODY = 5
    private const val STATE_READING_SAMPLES = 6

    private const val AVIIF_KEYFRAME = 16

    /**
     * Maximum size to skip using [ExtractorInput.skip]. Boxes larger than this size are skipped
     * using [Extractor.RESULT_SEEK].
     */
    private const val RELOAD_MINIMUM_SEEK_DISTANCE = (256 * 1024).toLong()

    /**
     * Skips one byte from the given [input] if the current position is odd.
     *
     * <p>This isn't documented anywhere, but AVI files are aligned to even bytes and fill gaps with
     * zeros.
     */
    @Throws(IOException::class)
    private fun alignInputToEvenPosition(input: ExtractorInput) {
      if ((input.position and 1L) == 1L) {
        input.skipFully(1)
      }
    }
  }
}
