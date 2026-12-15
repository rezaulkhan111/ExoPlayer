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

import com.google.android.exoplayer2.util.ParsableByteArray

/** Wrapper around the AVIMAINHEADER structure */
internal class AviMainHeaderChunk private constructor(
  @JvmField val frameDurationUs: Int,
  @JvmField val flags: Int,
  @JvmField val totalFrames: Int,
  @JvmField val streams: Int,
) : AviChunk {

  override fun getType(): Int {
    return AviExtractor.FOURCC_avih
  }

  fun hasIndex(): Boolean {
    return (flags and AVIF_HAS_INDEX) == AVIF_HAS_INDEX
  }

  companion object {
    private const val AVIF_HAS_INDEX = 0x10

    @JvmStatic
    fun parseFrom(body: ParsableByteArray): AviMainHeaderChunk {
      val microSecPerFrame = body.readLittleEndianInt()
      body.skipBytes(8) // Skip dwMaxBytesPerSec (4 bytes), dwPaddingGranularity (4 bytes).
      val flags = body.readLittleEndianInt()
      val totalFrames = body.readLittleEndianInt()
      body.skipBytes(4) // dwInitialFrames (4 bytes).
      val streams = body.readLittleEndianInt()
      body.skipBytes(12) // dwSuggestedBufferSize (4 bytes), dwWidth (4 bytes), dwHeight (4 bytes).
      return AviMainHeaderChunk(microSecPerFrame, flags, totalFrames, streams)
    }
  }
}
