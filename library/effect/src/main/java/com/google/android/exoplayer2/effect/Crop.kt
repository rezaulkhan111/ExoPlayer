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
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkStateNotNull
import com.google.android.exoplayer2.util.GlUtil
import kotlin.math.roundToInt

/**
 * Specifies a crop to apply in the vertex shader.
 *
 * <p>The background color of the output frame will be black, with alpha = 0 if applicable.
 */
class Crop(
    private val left: Float,
    private val right: Float,
    private val bottom: Float,
    private val top: Float
) : MatrixTransformation {

  private var transformationMatrix: Matrix = Matrix()

  init {
    checkArgument(right > left, "right value $right should be greater than left value $left")
    checkArgument(top > bottom, "top value $top should be greater than bottom value $bottom")
  }

  override fun configure(inputWidth: Int, inputHeight: Int): Pair<Int, Int> {
    checkArgument(inputWidth > 0, "inputWidth must be positive")
    checkArgument(inputHeight > 0, "inputHeight must be positive")

    transformationMatrix = Matrix()
    if (left == -1f && right == 1f && bottom == -1f && top == 1f) {
      return Pair.create(inputWidth, inputHeight)
    }

    val scaleX = (right - left) / GlUtil.LENGTH_NDC
    val scaleY = (top - bottom) / GlUtil.LENGTH_NDC
    val centerX = (left + right) / 2
    val centerY = (bottom + top) / 2

    transformationMatrix.postTranslate(-centerX, -centerY)
    transformationMatrix.postScale(1f / scaleX, 1f / scaleY)

    val outputWidth = (inputWidth * scaleX).roundToInt()
    val outputHeight = (inputHeight * scaleY).roundToInt()
    return Pair.create(outputWidth, outputHeight)
  }

  override fun getMatrix(presentationTimeUs: Long): Matrix {
    return checkStateNotNull(transformationMatrix, "configure must be called first")!!
  }
}
