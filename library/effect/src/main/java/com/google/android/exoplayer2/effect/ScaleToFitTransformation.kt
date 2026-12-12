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
import com.google.errorprone.annotations.CanIgnoreReturnValue
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Specifies a simple rotation and/or scale to apply in the vertex shader.
 */
class ScaleToFitTransformation private constructor(
    scaleX: Float,
    scaleY: Float,
    rotationDegrees: Float
) : MatrixTransformation {

  /** A builder for [ScaleToFitTransformation] instances. */
  class Builder {
    private var scaleX = 1f
    private var scaleY = 1f
    private var rotationDegrees = 0f

    @CanIgnoreReturnValue
    fun setScale(scaleX: Float, scaleY: Float): Builder {
      this.scaleX = scaleX
      this.scaleY = scaleY
      return this
    }

    @CanIgnoreReturnValue
    fun setRotationDegrees(rotationDegrees: Float): Builder {
      this.rotationDegrees = rotationDegrees
      return this
    }

    fun build(): ScaleToFitTransformation {
      return ScaleToFitTransformation(scaleX, scaleY, rotationDegrees)
    }
  }

  private val transformationMatrix: Matrix = Matrix().apply {
    postScale(scaleX, scaleY)
    postRotate(rotationDegrees)
  }

  private var adjustedTransformationMatrix: Matrix? = null

  override fun configure(inputWidth: Int, inputHeight: Int): Pair<Int, Int> {
    checkArgument(inputWidth > 0, "inputWidth must be positive")
    checkArgument(inputHeight > 0, "inputHeight must be positive")

    val adjMatrix = Matrix(transformationMatrix)
    adjustedTransformationMatrix = adjMatrix

    if (transformationMatrix.isIdentity) {
      return Pair.create(inputWidth, inputHeight)
    }

    val inputAspectRatio = inputWidth.toFloat() / inputHeight
    adjMatrix.preScale(inputAspectRatio, 1f)
    adjMatrix.postScale(1f / inputAspectRatio, 1f)

    val transformOnNdcPoints = arrayOf(
        floatArrayOf(-1f, -1f, 0f, 1f),
        floatArrayOf(-1f, 1f, 0f, 1f),
        floatArrayOf(1f, -1f, 0f, 1f),
        floatArrayOf(1f, 1f, 0f, 1f)
    )
    var minX = Float.MAX_VALUE
    var maxX = Float.MIN_VALUE
    var minY = Float.MAX_VALUE
    var maxY = Float.MIN_VALUE
    for (transformOnNdcPoint in transformOnNdcPoints) {
      adjMatrix.mapPoints(transformOnNdcPoint)
      minX = min(minX, transformOnNdcPoint[0])
      maxX = max(maxX, transformOnNdcPoint[0])
      minY = min(minY, transformOnNdcPoint[1])
      maxY = max(maxY, transformOnNdcPoint[1])
    }

    val scaleX = (maxX - minX) / GlUtil.LENGTH_NDC
    val scaleY = (maxY - minY) / GlUtil.LENGTH_NDC
    adjMatrix.postScale(1f / scaleX, 1f / scaleY)
    return Pair.create((inputWidth * scaleX).roundToInt(), (inputHeight * scaleY).roundToInt())
  }

  override fun getMatrix(presentationTimeUs: Long): Matrix {
    return checkStateNotNull(adjustedTransformationMatrix, "configure must be called first")!!
  }
}
