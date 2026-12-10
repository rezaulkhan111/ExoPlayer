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

import androidx.annotation.IntDef
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** The projection mesh used with 360/VR videos. */
internal class Projection(
  @JvmField val leftMesh: Mesh,
  @JvmField val rightMesh: Mesh,
  @JvmField val stereoMode: Int,
) {

  /** Whether the left and right mesh are identical. */
  @JvmField
  val singleMesh: Boolean = leftMesh == rightMesh

  /**
   * Creates a Projection with single mesh.
   *
   * @param mesh the Mesh for both eyes.
   * @param stereoMode A [C.StereoMode] value.
   */
  constructor(mesh: Mesh, stereoMode: Int) : this(mesh, mesh, stereoMode)

  /** Enforces allowed (sub) mesh draw modes. */
  @MustBeDocumented
  @Retention(AnnotationRetention.SOURCE)
  @Target(
    AnnotationTarget.TYPE,
    AnnotationTarget.VALUE_PARAMETER,
    AnnotationTarget.FIELD,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.FUNCTION
  )
  @IntDef(DRAW_MODE_TRIANGLES, DRAW_MODE_TRIANGLES_STRIP, DRAW_MODE_TRIANGLES_FAN)
  annotation class DrawMode

  /** The sub mesh associated with the [Mesh]. */
  class SubMesh(
    @JvmField val textureId: Int,
    @JvmField val vertices: FloatArray,
    @JvmField val textureCoords: FloatArray,
    @param:DrawMode @JvmField val mode: Int,
  ) {
    init {
      Assertions.checkArgument(
        vertices.size * TEXTURE_COORDS_PER_VERTEX.toLong() ==
          textureCoords.size * POSITION_COORDS_PER_VERTEX.toLong()
      )
    }

    /** Returns the SubMesh vertex count. */
    fun getVertexCount(): Int {
      return vertices.size / POSITION_COORDS_PER_VERTEX
    }

    companion object {
      /** Texture ID for video frames. */
      const val VIDEO_TEXTURE_ID: Int = 0
    }
  }

  /** A Mesh associated with the projection scene. */
  class Mesh(private vararg val subMeshes: SubMesh) {

    /** Returns the number of sub meshes. */
    fun getSubMeshCount(): Int {
      return subMeshes.size
    }

    /** Returns the SubMesh for the given index. */
    fun getSubMesh(index: Int): SubMesh {
      return subMeshes[index]
    }
  }

  companion object {
    /** Triangle draw mode. */
    const val DRAW_MODE_TRIANGLES: Int = 0

    /** Triangle strip draw mode. */
    const val DRAW_MODE_TRIANGLES_STRIP: Int = 1

    /** Triangle fan draw mode. */
    const val DRAW_MODE_TRIANGLES_FAN: Int = 2

    /** Number of position coordinates per vertex. */
    const val TEXTURE_COORDS_PER_VERTEX: Int = 2

    /** Number of texture coordinates per vertex. */
    const val POSITION_COORDS_PER_VERTEX: Int = 3

    /**
     * Generates a complete sphere equirectangular projection.
     *
     * @param stereoMode A [C.StereoMode] value.
     */
    @JvmStatic
    fun createEquirectangular(stereoMode: Int): Projection {
      return createEquirectangular(
        /* radius= */ 50f, // Should be large enough that there are no stereo artifacts.
        /* latitudes= */ 36, // Should be large enough to prevent videos looking wavy.
        /* longitudes= */ 72, // Should be large enough to prevent videos looking wavy.
        /* verticalFovDegrees= */ 180f,
        /* horizontalFovDegrees= */ 360f,
        stereoMode,
      )
    }

    /**
     * Generates an equirectangular projection.
     *
     * @param radius Size of the sphere. Must be &gt; 0.
     * @param latitudes Number of rows that make up the sphere. Must be &gt;= 1.
     * @param longitudes Number of columns that make up the sphere. Must be &gt;= 1.
     * @param verticalFovDegrees Total latitudinal degrees that are covered by the sphere. Must be in
     *     (0, 180].
     * @param horizontalFovDegrees Total longitudinal degrees that are covered by the sphere.Must be
     *     in (0, 360].
     * @param stereoMode A [C.StereoMode] value.
     * @return an equirectangular projection.
     */
    @JvmStatic
    fun createEquirectangular(
      radius: Float,
      latitudes: Int,
      longitudes: Int,
      verticalFovDegrees: Float,
      horizontalFovDegrees: Float,
      stereoMode: Int,
    ): Projection {
      Assertions.checkArgument(radius > 0)
      Assertions.checkArgument(latitudes >= 1)
      Assertions.checkArgument(longitudes >= 1)
      Assertions.checkArgument(verticalFovDegrees > 0 && verticalFovDegrees <= 180)
      Assertions.checkArgument(horizontalFovDegrees > 0 && horizontalFovDegrees <= 360)

      // Compute angular size in radians of each UV quad.
      val verticalFovRads = Math.toRadians(verticalFovDegrees.toDouble()).toFloat()
      val horizontalFovRads = Math.toRadians(horizontalFovDegrees.toDouble()).toFloat()
      val quadHeightRads = verticalFovRads / latitudes
      val quadWidthRads = horizontalFovRads / longitudes

      // Each latitude strip has 2 * (longitudes quads + extra edge) vertices + 2 degenerate vertices.
      val vertexCount = (2 * (longitudes + 1) + 2) * latitudes
      // Buffer to return.
      val vertexData = FloatArray(vertexCount * POSITION_COORDS_PER_VERTEX)
      val textureData = FloatArray(vertexCount * TEXTURE_COORDS_PER_VERTEX)

      // Generate the data for the sphere which is a set of triangle strips representing each
      // latitude band.
      var vOffset = 0 // Offset into the vertexData array.
      var tOffset = 0 // Offset into the textureData array.
      // (i, j) represents a quad in the equirectangular sphere.
      for (j in 0 until latitudes) { // For each horizontal triangle strip.
        // Each latitude band lies between the two phi values. Each vertical edge on a band lies on
        // a theta value.
        val phiLow = quadHeightRads * j - verticalFovRads / 2
        val phiHigh = quadHeightRads * (j + 1) - verticalFovRads / 2

        for (i in 0..longitudes) { // For each vertical edge in the band.
          for (k in 0 until 2) { // For low and high points on an edge.
            // For each point, determine its position in polar coordinates.
            val phi = if (k == 0) phiLow else phiHigh
            val theta = quadWidthRads * i + PI.toFloat() - horizontalFovRads / 2

            // Set vertex position data as Cartesian coordinates.
            vertexData[vOffset++] =
              -(radius * sin(theta.toDouble()) * cos(phi.toDouble())).toFloat()
            vertexData[vOffset++] = (radius * sin(phi.toDouble())).toFloat()
            vertexData[vOffset++] =
              (radius * cos(theta.toDouble()) * cos(phi.toDouble())).toFloat()

            textureData[tOffset++] = i * quadWidthRads / horizontalFovRads
            textureData[tOffset++] = (j + k) * quadHeightRads / verticalFovRads

            // Break up the triangle strip with degenerate vertices by copying first and last points.
            if ((i == 0 && k == 0) || (i == longitudes && k == 1)) {
              System.arraycopy(
                vertexData,
                vOffset - POSITION_COORDS_PER_VERTEX,
                vertexData,
                vOffset,
                POSITION_COORDS_PER_VERTEX,
              )
              vOffset += POSITION_COORDS_PER_VERTEX
              System.arraycopy(
                textureData,
                tOffset - TEXTURE_COORDS_PER_VERTEX,
                textureData,
                tOffset,
                TEXTURE_COORDS_PER_VERTEX,
              )
              tOffset += TEXTURE_COORDS_PER_VERTEX
            }
          }
          // Move on to the next vertical edge in the triangle strip.
        }
        // Move on to the next triangle strip.
      }
      val subMesh =
        SubMesh(SubMesh.VIDEO_TEXTURE_ID, vertexData, textureData, DRAW_MODE_TRIANGLES_STRIP)
      return Projection(Mesh(subMesh), stereoMode)
    }
  }
}
