/*
 * Copyright (C) 2018 The Android Open Source Project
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
package com.google.android.exoplayer2.video.spherical

import android.opengl.Matrix
import com.google.android.exoplayer2.util.GlUtil
import com.google.android.exoplayer2.util.TimedValueQueue
import kotlin.math.sqrt

/**
 * This class serves multiple purposes:
 *
 * <ul>
 *   <li>Queues the rotation metadata extracted from camera motion track.
 *   <li>Converts the metadata to rotation matrices in OpenGl coordinate system.
 *   <li>Recenters the rotations to componsate the yaw of the initial rotation.
 * </ul>
 */
internal class FrameRotationQueue {
  private val recenterMatrix: FloatArray = FloatArray(16)
  private val rotationMatrix: FloatArray = FloatArray(16)
  private val rotations: TimedValueQueue<FloatArray> = TimedValueQueue()
  private var recenterMatrixComputed: Boolean = false

  /**
   * Sets a rotation for a given timestamp.
   *
   * @param timestampUs Timestamp of the rotation.
   * @param angleAxis Angle axis orientation in radians representing the rotation from camera
   *     coordinate system to world coordinate system.
   */
  fun setRotation(timestampUs: Long, angleAxis: FloatArray) {
    rotations.add(timestampUs, angleAxis)
  }

  /** Removes all of the rotations and forces rotations to be recentered. */
  fun reset() {
    rotations.clear()
    recenterMatrixComputed = false
  }

  /**
   * Copies the rotation matrix with the greatest timestamp which is less than or equal to the given
   * timestamp to [matrix]. Removes all older rotations and the returned one from the queue.
   * Does nothing if there is no such rotation.
   *
   * @param matrix The rotation matrix.
   * @param timestampUs The time in microseconds to query the rotation.
   * @return Whether a rotation matrix is copied to [matrix].
   */
  fun pollRotationMatrix(matrix: FloatArray, timestampUs: Long): Boolean {
    val rotation = rotations.pollFloor(timestampUs) ?: return false
    // TODO [Internal: b/113315546]: Slerp between the floor and ceil rotation.
    getRotationMatrixFromAngleAxis(rotationMatrix, rotation)
    if (!recenterMatrixComputed) {
      computeRecenterMatrix(recenterMatrix, rotationMatrix)
      recenterMatrixComputed = true
    }
    Matrix.multiplyMM(matrix, 0, recenterMatrix, 0, rotationMatrix, 0)
    return true
  }

  companion object {
    /**
     * Computes a recentering matrix from the given angle-axis rotation only accounting for yaw.
     * Roll and tilt will not be compensated.
     *
     * @param recenterMatrix The recenter matrix.
     * @param rotationMatrix The rotation matrix.
     */
    @JvmStatic
    fun computeRecenterMatrix(recenterMatrix: FloatArray, rotationMatrix: FloatArray) {
      // The re-centering matrix is computed as follows:
      // recenter.row(2) = temp.col(2).transpose();
      // recenter.row(0) = recenter.row(1).cross(recenter.row(2)).normalized();
      // recenter.row(2) = recenter.row(0).cross(recenter.row(1)).normalized();
      //             | temp[10]  0   -temp[8]    0|
      //             | 0         1    0          0|
      // recenter =  | temp[8]   0    temp[10]   0|
      //             | 0         0    0          1|
      GlUtil.setToIdentity(recenterMatrix)
      val normRowSqr =
        (rotationMatrix[10] * rotationMatrix[10]) + (rotationMatrix[8] * rotationMatrix[8])
      val normRow = sqrt(normRowSqr)
      recenterMatrix[0] = rotationMatrix[10] / normRow
      recenterMatrix[2] = rotationMatrix[8] / normRow
      recenterMatrix[8] = -rotationMatrix[8] / normRow
      recenterMatrix[10] = rotationMatrix[10] / normRow
    }

    private fun getRotationMatrixFromAngleAxis(matrix: FloatArray, angleAxis: FloatArray) {
      // Convert coordinates to OpenGL coordinates.
      // CAMM motion metadata: +x right, +y down, and +z forward.
      // OpenGL: +x right, +y up, -z forwards
      val x = angleAxis[0]
      val y = -angleAxis[1]
      val z = -angleAxis[2]
      val angleRad = Matrix.length(x, y, z)
      if (angleRad != 0f) {
        val angleDeg = Math.toDegrees(angleRad.toDouble()).toFloat()
        Matrix.setRotateM(matrix, 0, angleDeg, x / angleRad, y / angleRad, z / angleRad)
      } else {
        GlUtil.setToIdentity(matrix)
      }
    }
  }
}
