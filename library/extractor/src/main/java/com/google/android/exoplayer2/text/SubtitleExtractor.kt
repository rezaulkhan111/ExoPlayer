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
package com.google.android.exoplayer2.text

import androidx.annotation.IntDef
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.ParserException
import com.google.android.exoplayer2.extractor.Extractor
import com.google.android.exoplayer2.extractor.ExtractorInput
import com.google.android.exoplayer2.extractor.ExtractorOutput
import com.google.android.exoplayer2.extractor.IndexSeekMap
import com.google.android.exoplayer2.extractor.PositionHolder
import com.google.android.exoplayer2.extractor.TrackOutput
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.Assertions.checkStateNotNull
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.ParsableByteArray
import com.google.android.exoplayer2.util.Util
import com.google.common.primitives.Ints
import java.io.IOException
import java.io.InterruptedIOException
import java.util.ArrayList

/** Generic extractor for extracting subtitles from various subtitle formats. */
open class SubtitleExtractor(
    private val subtitleDecoder: SubtitleDecoder,
    format: Format
) : Extractor {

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
      STATE_CREATED,
      STATE_INITIALIZED,
      STATE_EXTRACTING,
      STATE_SEEKING,
      STATE_FINISHED,
      STATE_RELEASED
  )
  private annotation class State

  private val cueEncoder: CueEncoder = CueEncoder()
  private val subtitleData: ParsableByteArray = ParsableByteArray()
  private val format: Format =
      format
          .buildUpon()
          .setSampleMimeType(MimeTypes.TEXT_EXOPLAYER_CUES)
          .setCodecs(format.sampleMimeType)
          .build()

  private val timestamps: MutableList<Long> = ArrayList()
  private val samples: MutableList<ParsableByteArray> = ArrayList()

  private var extractorOutput: ExtractorOutput? = null
  private var trackOutput: TrackOutput? = null
  private var bytesRead = 0
  @State private var state = STATE_CREATED
  private var seekTimeUs = C.TIME_UNSET

  @Throws(IOException::class)
  override fun sniff(input: ExtractorInput?): Boolean {
    return true
  }

  override fun init(output: ExtractorOutput?) {
    checkState(state == STATE_CREATED)
    val extOutput = checkNotNull(output)
    extractorOutput = extOutput
    val trkOutput = extOutput.track(/* id= */ 0, C.TRACK_TYPE_TEXT)!!
    trackOutput = trkOutput
    extOutput.endTracks()
    extOutput.seekMap(
        IndexSeekMap(
            /* positions= */ longArrayOf(0),
            /* timesUs= */ longArrayOf(0),
            /* durationUs= */ C.TIME_UNSET))
    trkOutput.format(format)
    state = STATE_INITIALIZED
  }

  @Throws(IOException::class)
  override fun read(input: ExtractorInput?, seekPosition: PositionHolder?): Int {
    val inputData = checkNotNull(input)
    checkState(state != STATE_CREATED && state != STATE_RELEASED)
    if (state == STATE_INITIALIZED) {
      subtitleData.reset(
          if (inputData.length != C.LENGTH_UNSET.toLong())
            Ints.checkedCast(inputData.length)
          else DEFAULT_BUFFER_SIZE)
      bytesRead = 0
      state = STATE_EXTRACTING
    }
    if (state == STATE_EXTRACTING) {
      val inputFinished = readFromInput(inputData)
      if (inputFinished) {
        decode()
        writeToOutput()
        state = STATE_FINISHED
      }
    }
    if (state == STATE_SEEKING) {
      val inputFinished = skipInput(inputData)
      if (inputFinished) {
        writeToOutput()
        state = STATE_FINISHED
      }
    }
    return if (state == STATE_FINISHED) {
      Extractor.RESULT_END_OF_INPUT
    } else Extractor.RESULT_CONTINUE
  }

  override fun seek(position: Long, timeUs: Long) {
    checkState(state != STATE_CREATED && state != STATE_RELEASED)
    seekTimeUs = timeUs
    if (state == STATE_EXTRACTING) {
      state = STATE_INITIALIZED
    }
    if (state == STATE_FINISHED) {
      state = STATE_SEEKING
    }
  }

  override fun release() {
    if (state == STATE_RELEASED) {
      return
    }
    subtitleDecoder.release()
    state = STATE_RELEASED
  }

  @Throws(IOException::class)
  private fun skipInput(input: ExtractorInput): Boolean {
    val lengthToSkip =
        if (input.length != C.LENGTH_UNSET.toLong())
          Ints.checkedCast(input.length)
        else DEFAULT_BUFFER_SIZE
    return input.skip(lengthToSkip) == C.RESULT_END_OF_INPUT
  }

  @Throws(IOException::class)
  private fun readFromInput(input: ExtractorInput): Boolean {
    if (subtitleData.capacity() == bytesRead) {
      subtitleData.ensureCapacity(bytesRead + DEFAULT_BUFFER_SIZE)
    }
    val readResult =
        input.read(subtitleData.data!!, bytesRead, subtitleData.capacity() - bytesRead)
    if (readResult != C.RESULT_END_OF_INPUT) {
      bytesRead += readResult
    }
    val inputLength = input.length
    return (inputLength != C.LENGTH_UNSET.toLong() && bytesRead.toLong() == inputLength) ||
        readResult == C.RESULT_END_OF_INPUT
  }

  @Throws(IOException::class)
  @Suppress("UNCHECKED_CAST")
  private fun decode() {
    try {
      var inputBuffer: SubtitleInputBuffer? = subtitleDecoder.dequeueInputBuffer()
      while (inputBuffer == null) {
        Thread.sleep(5)
        inputBuffer = subtitleDecoder.dequeueInputBuffer()
      }
      inputBuffer.ensureSpaceForWrite(bytesRead)
      val bufData = checkNotNull(inputBuffer.data)!!
      bufData.put(subtitleData.data!!, 0, bytesRead)
      bufData.limit(bytesRead)
      subtitleDecoder.queueInputBuffer(inputBuffer)
      var outputBuffer: SubtitleOutputBuffer? = subtitleDecoder.dequeueOutputBuffer()
      while (outputBuffer == null) {
        Thread.sleep(5)
        outputBuffer = subtitleDecoder.dequeueOutputBuffer()
      }
      for (i in 0 until outputBuffer.getEventTimeCount()) {
        val cues = outputBuffer.getCues(outputBuffer.getEventTime(i)) as List<Cue>
        val cuesSample = cueEncoder.encode(cues)
        timestamps.add(outputBuffer.getEventTime(i))
        samples.add(ParsableByteArray(cuesSample))
      }
      outputBuffer.release()
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
      throw InterruptedIOException()
    } catch (e: SubtitleDecoderException) {
      throw ParserException.createForMalformedContainer("SubtitleDecoder failed.", e)
    }
  }

  private fun writeToOutput() {
    val trkOutput = checkStateNotNull(this.trackOutput)!!
    checkState(timestamps.size == samples.size)
    val index =
        if (seekTimeUs == C.TIME_UNSET) 0
        else Util.binarySearchFloor(
            timestamps, seekTimeUs, /* inclusive= */ true, /* stayInBounds= */ true)
    for (i in index until samples.size) {
      val sample = samples[i]
      sample.setPosition(0)
      val size = sample.data!!.size
      trkOutput.sampleData(sample, size)
      trkOutput.sampleMetadata(
          /* timeUs= */ timestamps[i],
          /* flags= */ C.BUFFER_FLAG_KEY_FRAME,
          /* size= */ size,
          /* offset= */ 0,
          /* cryptoData= */ null)
    }
  }

  companion object {
    private const val STATE_CREATED = 0
    private const val STATE_INITIALIZED = 1
    private const val STATE_EXTRACTING = 2
    private const val STATE_SEEKING = 3
    private const val STATE_FINISHED = 4
    private const val STATE_RELEASED = 5

    private const val DEFAULT_BUFFER_SIZE = 1024
  }
}
