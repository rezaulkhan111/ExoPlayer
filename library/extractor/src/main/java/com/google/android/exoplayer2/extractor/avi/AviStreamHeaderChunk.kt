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

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.ParsableByteArray
import com.google.android.exoplayer2.util.Util

/** Parses and holds information from the AVISTREAMHEADER structure. */
internal class AviStreamHeaderChunk private constructor(
  @JvmField val streamType: Int,
  @JvmField val initialFrames: Int,
  @JvmField val scale: Int,
  @JvmField val rate: Int,
  @JvmField val length: Int,
  @JvmField val suggestedBufferSize: Int,
) : AviChunk {

  override fun getType(): Int {
    return AviExtractor.FOURCC_strh
  }

  @C.TrackType
  fun getTrackType(): Int {
    return when (streamType) {
      AviExtractor.FOURCC_auds -> C.TRACK_TYPE_AUDIO
      AviExtractor.FOURCC_vids -> C.TRACK_TYPE_VIDEO
      AviExtractor.FOURCC_txts -> C.TRACK_TYPE_TEXT
      else -> {
        Log.w(TAG, "Found unsupported streamType fourCC: " + Integer.toHexString(streamType))
        C.TRACK_TYPE_UNKNOWN
      }
    }
  }

  fun getFrameRate(): Float {
    return rate / scale.toFloat()
  }

  val durationUs: Long
    get() = Util.scaleLargeTimestamp(
      /* timestamp= */ length.toLong(),
      /* multiplier= */ C.MICROS_PER_SECOND * scale,
      /* divisor= */ rate.toLong()
    )

  fun getDurationUs(): Long = durationUs

  companion object {
    private const val TAG = "AviStreamHeaderChunk"

    @JvmStatic
    fun parseFrom(body: ParsableByteArray): AviStreamHeaderChunk {
      val streamType = body.readLittleEndianInt()
      body.skipBytes(12) // fccHandler (4 bytes), dwFlags (4 bytes), wPriority (2 bytes),
      // wLanguage (2 bytes).
      val initialFrames = body.readLittleEndianInt()
      val scale = body.readLittleEndianInt()
      val rate = body.readLittleEndianInt()
      body.skipBytes(4) // dwStart (4 bytes).
      val length = body.readLittleEndianInt()
      val suggestedBufferSize = body.readLittleEndianInt()
      body.skipBytes(8) // dwQuality (4 bytes), dwSampleSize (4 bytes).
      return AviStreamHeaderChunk(
        streamType, initialFrames, scale, rate, length, suggestedBufferSize
      )
    }
  }
}
