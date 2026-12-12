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
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.FrameProcessingException
import com.google.errorprone.annotations.CanIgnoreReturnValue

/** Adjusts the HSL (Hue, Saturation, and Lightness) of a frame. */
open class HslAdjustment private constructor(
    /** Indicates the hue adjustment in degrees. */
    @JvmField val hueAdjustmentDegrees: Float,
    /** Indicates the saturation adjustment. */
    @JvmField val saturationAdjustment: Float,
    /** Indicates the lightness adjustment. */
    @JvmField val lightnessAdjustment: Float
) : GlEffect {

  /** A builder for [HslAdjustment] instances. */
  class Builder {
    private var hueAdjustment: Float = 0f
    private var saturationAdjustment: Float = 0f
    private var lightnessAdjustment: Float = 0f

    /**
     * Rotates the hue of the frame by `hueAdjustmentDegrees`.
     */
    @CanIgnoreReturnValue
    fun adjustHue(hueAdjustmentDegrees: Float): Builder {
      hueAdjustment = hueAdjustmentDegrees % 360
      return this
    }

    /**
     * Adjusts the saturation of the frame by `saturationAdjustment`.
     */
    @CanIgnoreReturnValue
    fun adjustSaturation(saturationAdjustment: Float): Builder {
      checkArgument(
          saturationAdjustment in -100.0f..100.0f,
          "Can adjust the saturation by only 100 in either direction, but provided $saturationAdjustment")
      this.saturationAdjustment = saturationAdjustment
      return this
    }

    /**
     * Adjusts the lightness of the frame by `lightnessAdjustment`.
     */
    @CanIgnoreReturnValue
    fun adjustLightness(lightnessAdjustment: Float): Builder {
      checkArgument(
          lightnessAdjustment in -100.0f..100.0f,
          "Can adjust the lightness by only 100 in either direction, but provided $lightnessAdjustment")
      this.lightnessAdjustment = lightnessAdjustment
      return this
    }

    /** Creates a new [HslAdjustment] instance. */
    fun build(): HslAdjustment {
      return HslAdjustment(hueAdjustment, saturationAdjustment, lightnessAdjustment)
    }
  }

  @Throws(FrameProcessingException::class)
  override fun toGlTextureProcessor(context: Context, useHdr: Boolean): GlTextureProcessor {
    return HslProcessor(context, /* hslAdjustment= */ this, useHdr)
  }
}
