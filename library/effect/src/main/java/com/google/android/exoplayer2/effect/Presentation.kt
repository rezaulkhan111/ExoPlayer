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

import android.graphics.Matrix
import android.util.Pair
import androidx.annotation.IntDef
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkStateNotNull
import kotlin.math.roundToInt

/**
 * Controls how a frame is presented with options to set the output resolution and choose how to map
 * the input pixels onto the output frame geometry.
 */
class Presentation private constructor(
    width: Int,
    height: Int,
    aspectRatio: Float,
    @Layout var layout: Int
) : MatrixTransformation {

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
  @IntDef(LAYOUT_SCALE_TO_FIT, LAYOUT_SCALE_TO_FIT_WITH_CROP, LAYOUT_STRETCH_TO_FIT)
  annotation class Layout

  private val requestedWidthPixels: Int = width
  private val requestedHeightPixels: Int = height
  private var requestedAspectRatio: Float = aspectRatio

  private var outputWidth: Float = C.LENGTH_UNSET.toFloat()
  private var outputHeight: Float = C.LENGTH_UNSET.toFloat()
  private var transformationMatrix: Matrix = Matrix()

  init {
    checkArgument(
        aspectRatio == C.LENGTH_UNSET.toFloat() || width == C.LENGTH_UNSET,
        "width and aspect ratio should not both be set")
  }

  override fun configure(inputWidth: Int, inputHeight: Int): Pair<Int, Int> {
    checkArgument(inputWidth > 0, "inputWidth must be positive")
    checkArgument(inputHeight > 0, "inputHeight must be positive")

    transformationMatrix = Matrix()
    outputWidth = inputWidth.toFloat()
    outputHeight = inputHeight.toFloat()

    if (requestedWidthPixels != C.LENGTH_UNSET && requestedHeightPixels != C.LENGTH_UNSET) {
      requestedAspectRatio = requestedWidthPixels.toFloat() / requestedHeightPixels
    }

    if (requestedAspectRatio != C.LENGTH_UNSET.toFloat()) {
      applyAspectRatio()
    }

    if (requestedHeightPixels != C.LENGTH_UNSET) {
      if (requestedWidthPixels != C.LENGTH_UNSET) {
        outputWidth = requestedWidthPixels.toFloat()
      } else {
        outputWidth = requestedHeightPixels * outputWidth / outputHeight
      }
      outputHeight = requestedHeightPixels.toFloat()
    }
    return Pair.create(outputWidth.roundToInt(), outputHeight.roundToInt())
  }

  override fun getMatrix(presentationTimeUs: Long): Matrix {
    return checkStateNotNull(transformationMatrix, "configure must be called first")!!
  }

  private fun applyAspectRatio() {
    val inputAspectRatio = outputWidth / outputHeight
    if (layout == LAYOUT_SCALE_TO_FIT) {
      if (requestedAspectRatio > inputAspectRatio) {
        transformationMatrix.setScale(inputAspectRatio / requestedAspectRatio, 1f)
        outputWidth = outputHeight * requestedAspectRatio
      } else {
        transformationMatrix.setScale(1f, requestedAspectRatio / inputAspectRatio)
        outputHeight = outputWidth / requestedAspectRatio
      }
    } else if (layout == LAYOUT_SCALE_TO_FIT_WITH_CROP) {
      if (requestedAspectRatio > inputAspectRatio) {
        transformationMatrix.setScale(1f, requestedAspectRatio / inputAspectRatio)
        outputHeight = outputWidth / requestedAspectRatio
      } else {
        transformationMatrix.setScale(inputAspectRatio / requestedAspectRatio, 1f)
        outputWidth = outputHeight * requestedAspectRatio
      }
    } else if (layout == LAYOUT_STRETCH_TO_FIT) {
      if (requestedAspectRatio > inputAspectRatio) {
        outputWidth = outputHeight * requestedAspectRatio
      } else {
        outputHeight = outputWidth / requestedAspectRatio
      }
    }
  }

  companion object {
    const val LAYOUT_SCALE_TO_FIT = 0
    const val LAYOUT_SCALE_TO_FIT_WITH_CROP = 1
    const val LAYOUT_STRETCH_TO_FIT = 2

    private const val ASPECT_RATIO_UNSET = -1f

    private fun checkLayout(@Layout layout: Int) {
      checkArgument(
          layout == LAYOUT_SCALE_TO_FIT ||
              layout == LAYOUT_SCALE_TO_FIT_WITH_CROP ||
              layout == LAYOUT_STRETCH_TO_FIT,
          "invalid layout $layout")
    }

    /** Creates a new [Presentation] instance. */
    @JvmStatic
    fun createForAspectRatio(aspectRatio: Float, @Layout layout: Int): Presentation {
      checkArgument(
          aspectRatio == C.LENGTH_UNSET.toFloat() || aspectRatio > 0,
          "aspect ratio $aspectRatio must be positive or unset")
      checkLayout(layout)
      return Presentation(
          /* width= */ C.LENGTH_UNSET, /* height= */ C.LENGTH_UNSET, aspectRatio, layout)
    }

    /** Creates a new [Presentation] instance. */
    @JvmStatic
    fun createForHeight(height: Int): Presentation {
      return Presentation(
          /* width= */ C.LENGTH_UNSET, height, ASPECT_RATIO_UNSET, LAYOUT_SCALE_TO_FIT)
    }

    /** Creates a new [Presentation] instance. */
    @JvmStatic
    fun createForWidthAndHeight(width: Int, height: Int, @Layout layout: Int): Presentation {
      checkArgument(width > 0, "width $width must be positive")
      checkArgument(height > 0, "height $height must be positive")
      checkLayout(layout)
      return Presentation(width, height, ASPECT_RATIO_UNSET, layout)
    }
  }
}
