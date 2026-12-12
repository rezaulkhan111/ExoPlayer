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

package com.google.android.exoplayer2.effect

import android.content.Context
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.FrameProcessingException

/** Provides common color filters. */
open class RgbFilter private constructor(private val colorFilter: Int) : RgbMatrix {

  private var useHdr: Boolean? = null

  private fun checkForConsistentHdrSetting(useHdr: Boolean) {
    if (this.useHdr == null) {
      this.useHdr = useHdr
    } else {
      checkState(this.useHdr == useHdr, "Changing HDR setting is not supported.")
    }
  }

  override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray {
    checkForConsistentHdrSetting(useHdr)
    return when (colorFilter) {
      COLOR_FILTER_GRAYSCALE_INDEX -> if (useHdr) FILTER_MATRIX_GRAYSCALE_HDR else FILTER_MATRIX_GRAYSCALE_SDR
      COLOR_FILTER_INVERTED_INDEX -> FILTER_MATRIX_INVERTED
      else -> throw IllegalStateException("Invalid color filter $colorFilter")
    }
  }

  @Throws(FrameProcessingException::class)
  override fun toGlTextureProcessor(context: Context, useHdr: Boolean): SingleFrameGlTextureProcessor {
    checkForConsistentHdrSetting(useHdr)
    return super.toGlTextureProcessor(context, useHdr)
  }

  companion object {
    private const val COLOR_FILTER_GRAYSCALE_INDEX = 1
    private const val COLOR_FILTER_INVERTED_INDEX = 2

    private val FILTER_MATRIX_GRAYSCALE_SDR = floatArrayOf(
        0.2126f, 0.2126f, 0.2126f, 0f,
        0.7152f, 0.7152f, 0.7152f, 0f,
        0.0722f, 0.0722f, 0.0722f, 0f,
        0f, 0f, 0f, 1f
    )

    private val FILTER_MATRIX_GRAYSCALE_HDR = floatArrayOf(
        0.2627f, 0.2627f, 0.2627f, 0f,
        0.6780f, 0.6780f, 0.6780f, 0f,
        0.0593f, 0.0593f, 0.0593f, 0f,
        0f, 0f, 0f, 1f
    )

    private val FILTER_MATRIX_INVERTED = floatArrayOf(
        -1f, 0f, 0f, 0f,
        0f, -1f, 0f, 0f,
        0f, 0f, -1f, 0f,
        1f, 1f, 1f, 1f
    )

    /** Creates a new grayscale [RgbFilter] instance. */
    @JvmStatic
    fun createGrayscaleFilter(): RgbFilter {
      return RgbFilter(COLOR_FILTER_GRAYSCALE_INDEX)
    }

    /** Creates a new inverted [RgbFilter] instance. */
    @JvmStatic
    fun createInvertedFilter(): RgbFilter {
      return RgbFilter(COLOR_FILTER_INVERTED_INDEX)
    }
  }
}
