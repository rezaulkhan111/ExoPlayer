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

import android.opengl.Matrix
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.GlUtil
import com.google.errorprone.annotations.CanIgnoreReturnValue

/** Scales the red, green, and blue color channels of a frame. */
class RgbAdjustment private constructor(private val rgbMatrix: FloatArray) : RgbMatrix {

  /** A builder for [RgbAdjustment] instances. */
  class Builder {
    private var redScale: Float = 1f
    private var greenScale: Float = 1f
    private var blueScale: Float = 1f

    /**
     * Scales the red channel of the frame by `redScale`.
     */
    @CanIgnoreReturnValue
    fun setRedScale(redScale: Float): Builder {
      checkArgument(0 <= redScale, "Red scale needs to be non-negative.")
      this.redScale = redScale
      return this
    }

    /**
     * Scales the green channel of the frame by `greenScale`.
     */
    @CanIgnoreReturnValue
    fun setGreenScale(greenScale: Float): Builder {
      checkArgument(0 <= greenScale, "Green scale needs to be non-negative.")
      this.greenScale = greenScale
      return this
    }

    /**
     * Scales the blue channel of the frame by `blueScale`.
     */
    @CanIgnoreReturnValue
    fun setBlueScale(blueScale: Float): Builder {
      checkArgument(0 <= blueScale, "Blue scale needs to be non-negative.")
      this.blueScale = blueScale
      return this
    }

    /** Creates a new [RgbAdjustment] instance. */
    fun build(): RgbAdjustment {
      val rgbMatrix = GlUtil.create4x4IdentityMatrix()
      Matrix.scaleM(rgbMatrix, 0, redScale, greenScale, blueScale)
      return RgbAdjustment(rgbMatrix)
    }
  }

  override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray {
    return rgbMatrix
  }
}
