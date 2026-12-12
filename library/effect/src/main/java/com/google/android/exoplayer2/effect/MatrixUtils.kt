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
import android.util.Pair
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.common.collect.ImmutableList
import java.util.Arrays

/** Utility functions for working with matrices, vertices, and polygons. */
internal class MatrixUtils private constructor() {

  companion object {

    private val NDC_CUBE =
        arrayOf(
            floatArrayOf(1f, 0f, 0f, 1f),
            floatArrayOf(-1f, 0f, 0f, 1f),
            floatArrayOf(0f, 1f, 0f, 1f),
            floatArrayOf(0f, -1f, 0f, 1f),
            floatArrayOf(0f, 0f, 1f, 1f),
            floatArrayOf(0f, 0f, -1f, 1f)
        )

    /**
     * Returns a 4x4, column-major [Matrix] float array, from an input [android.graphics.Matrix].
     *
     * <p>This is useful for converting to the 4x4 column-major format commonly used in OpenGL.
     */
    @JvmStatic
    fun getGlMatrixArray(matrix: android.graphics.Matrix): FloatArray {
      val matrix3x3Array = FloatArray(9)
      matrix.getValues(matrix3x3Array)
      val matrix4x4Array = getMatrix4x4Array(matrix3x3Array)

      val transposedMatrix4x4Array = FloatArray(16)
      Matrix.transposeM(
          transposedMatrix4x4Array, /* mTransOffset= */ 0, matrix4x4Array, /* mOffset= */ 0)

      return transposedMatrix4x4Array
    }

    private fun getMatrix4x4Array(matrix3x3Array: FloatArray): FloatArray {
      val matrix4x4Array = FloatArray(16)
      matrix4x4Array[10] = 1f
      for (inputRow in 0 until 3) {
        for (inputColumn in 0 until 3) {
          val outputRow = if (inputRow == 2) 3 else inputRow
          val outputColumn = if (inputColumn == 2) 3 else inputColumn
          matrix4x4Array[outputRow * 4 + outputColumn] = matrix3x3Array[inputRow * 3 + inputColumn]
        }
      }
      return matrix4x4Array
    }

    /**
     * Clips a convex polygon to normalized device coordinates (-1 to 1 on x, y, and z axes).
     *
     * @param polygonVertices The vertices in counter-clockwise order as 4 element vectors of
     *     homogeneous coordinates.
     * @return The vertices of the clipped polygon, in counter-clockwise order.
     */
    @JvmStatic
    fun clipConvexPolygonToNdcRange(
        polygonVertices: ImmutableList<FloatArray>
    ): ImmutableList<FloatArray> {
      checkArgument(polygonVertices.size >= 3, "A polygon must have at least 3 vertices.")

      var outputVertices = ImmutableList.Builder<FloatArray>().addAll(polygonVertices)
      for (clippingPlane in NDC_CUBE) {
        val inputVertices = outputVertices.build()
        outputVertices = ImmutableList.Builder()

        for (i in 0 until inputVertices.size) {
          val currentVertex = inputVertices[i]
          val previousVertex =
              inputVertices[(inputVertices.size + i - 1) % inputVertices.size]
          if (isInsideClippingHalfSpace(currentVertex, clippingPlane)) {
            if (!isInsideClippingHalfSpace(previousVertex, clippingPlane)) {
              val intersectionPoint =
                  computeIntersectionPoint(
                      clippingPlane, clippingPlane, previousVertex, currentVertex)
              if (!Arrays.equals(currentVertex, intersectionPoint)) {
                outputVertices.add(intersectionPoint)
              }
            }
            outputVertices.add(currentVertex)
          } else if (isInsideClippingHalfSpace(previousVertex, clippingPlane)) {
            val intersection =
                computeIntersectionPoint(clippingPlane, clippingPlane, previousVertex, currentVertex)
            if (!Arrays.equals(previousVertex, intersection)) {
              outputVertices.add(intersection)
            }
          }
        }
      }

      return outputVertices.build()
    }

    private fun isInsideClippingHalfSpace(point: FloatArray, clippingPlane: FloatArray): Boolean {
      checkArgument(clippingPlane.size == 4, "Expecting 4 plane parameters")
      return clippingPlane[0] * point[0] + clippingPlane[1] * point[1] + clippingPlane[2] * point[2] <= clippingPlane[3]
    }

    private fun computeIntersectionPoint(
        planePoint: FloatArray,
        planeParameters: FloatArray,
        linePoint1: FloatArray,
        linePoint2: FloatArray
    ): FloatArray {
      checkArgument(planeParameters.size == 4, "Expecting 4 plane parameters")

      val lineEquationParameter =
          ((planePoint[0] - linePoint1[0]) * planeParameters[0] +
              (planePoint[1] - linePoint1[1]) * planeParameters[1] +
              (planePoint[2] - linePoint1[2]) * planeParameters[2]) /
              ((linePoint2[0] - linePoint1[0]) * planeParameters[0] +
                  (linePoint2[1] - linePoint1[1]) * planeParameters[1] +
                  (linePoint2[2] - linePoint1[2]) * planeParameters[2])
      val x = linePoint1[0] + (linePoint2[0] - linePoint1[0]) * lineEquationParameter
      val y = linePoint1[1] + (linePoint2[1] - linePoint1[1]) * lineEquationParameter
      val z = linePoint1[2] + (linePoint2[2] - linePoint1[2]) * lineEquationParameter
      return floatArrayOf(x, y, z, 1f)
    }

    /**
     * Applies a transformation matrix to each point.
     *
     * @param transformationMatrix The 4x4 transformation matrix.
     * @param points The points as 4 element vectors of homogeneous coordinates (x,y,z,1).
     * @return The transformed points as 4 element vectors of homogeneous coordinates (x,y,z,1).
     */
    @JvmStatic
    fun transformPoints(
        transformationMatrix: FloatArray,
        points: ImmutableList<FloatArray>
    ): ImmutableList<FloatArray> {
      val transformedPoints = ImmutableList.Builder<FloatArray>()
      for (i in 0 until points.size) {
        val transformedPoint = FloatArray(4)
        Matrix.multiplyMV(
            transformedPoint,
            0,
            transformationMatrix,
            0,
            points[i],
            0)
        transformedPoint[0] /= transformedPoint[3]
        transformedPoint[1] /= transformedPoint[3]
        transformedPoint[2] /= transformedPoint[3]
        transformedPoint[3] = 1f
        transformedPoints.add(transformedPoint)
      }
      return transformedPoints.build()
    }

    /**
     * Returns the output frame size after applying the given list of [GlMatrixTransformation]s to an input frame with the given size.
     */
    @JvmStatic
    fun configureAndGetOutputSize(
        inputWidth: Int,
        inputHeight: Int,
        matrixTransformations: ImmutableList<GlMatrixTransformation>
    ): Pair<Int, Int> {
      checkArgument(inputWidth > 0, "inputWidth must be positive")
      checkArgument(inputHeight > 0, "inputHeight must be positive")

      var outputSize = Pair.create(inputWidth, inputHeight)
      for (i in 0 until matrixTransformations.size) {
        outputSize = matrixTransformations[i].configure(outputSize.first, outputSize.second)
      }

      return outputSize
    }
  }
}
