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
import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLUtils
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.FrameProcessingException
import com.google.android.exoplayer2.util.GlUtil
import com.google.android.exoplayer2.util.Util

/** Transforms the colors of a frame by applying the same color lookup table to each frame. */
open class SingleColorLut private constructor(private val lut: Bitmap) : ColorLut {

  private var lutTextureId: Int = Format.NO_VALUE

  override fun getLutTextureId(presentationTimeUs: Long): Int {
    checkState(
        lutTextureId != Format.NO_VALUE,
        "The LUT has not been stored as a texture in OpenGL yet. You must to call #toGlTextureProcessor() first.")
    return lutTextureId
  }

  override fun getLength(presentationTimeUs: Long): Int {
    return lut.width
  }

  @Throws(GlUtil.GlException::class)
  override fun release() {
    GlUtil.deleteTexture(lutTextureId)
  }

  @Throws(FrameProcessingException::class)
  override fun toGlTextureProcessor(context: Context, useHdr: Boolean): SingleFrameGlTextureProcessor {
    checkState(!useHdr, "HDR is currently not supported.")

    try {
      lutTextureId = storeLutAsTexture(lut)
    } catch (e: GlUtil.GlException) {
      throw FrameProcessingException("Could not store the LUT as a texture.", e)
    }

    return ColorLutProcessor(context, /* colorLut= */ this, useHdr)
  }

  companion object {

    /**
     * Creates a new instance from a 3D LUT cube.
     */
    @JvmStatic
    fun createFromCube(lutCube: Array<Array<IntArray>>): SingleColorLut {
      checkArgument(
          lutCube.isNotEmpty() && lutCube[0].isNotEmpty() && lutCube[0][0].isNotEmpty(),
          "LUT must have three dimensions.")
      checkArgument(
          lutCube.size == lutCube[0].size && lutCube.size == lutCube[0][0].size,
          Util.formatInvariant(
              "All three dimensions of a LUT must match, received %d x %d x %d.",
              lutCube.size, lutCube[0].size, lutCube[0][0].size))

      return SingleColorLut(transformCubeIntoBitmap(lutCube))
    }

    /**
     * Creates a new instance from a Bitmap LUT.
     */
    @JvmStatic
    fun createFromBitmap(lut: Bitmap): SingleColorLut {
      checkArgument(
          lut.width * lut.width == lut.height,
          Util.formatInvariant(
              "LUT needs to be in a N x N^2 format, received %d x %d.",
              lut.width, lut.height))
      checkArgument(
          lut.config == Bitmap.Config.ARGB_8888, "Color representation needs to be ARGB_8888.")

      return SingleColorLut(lut)
    }

    private fun transformCubeIntoBitmap(cube: Array<Array<IntArray>>): Bitmap {
      val length = cube.size
      val bitmapColorsArray = IntArray(length * length * length)

      for (r in 0 until length) {
        for (g in 0 until length) {
          for (b in 0 until length) {
            val color = cube[r][g][b]
            val planePosition = b + length * (g + length * r)
            bitmapColorsArray[planePosition] = color
          }
        }
      }

      return Bitmap.createBitmap(
          bitmapColorsArray,
          /* width= */ length,
          /* height= */ length * length,
          Bitmap.Config.ARGB_8888)
    }

    @Throws(GlUtil.GlException::class)
    private fun storeLutAsTexture(bitmap: Bitmap): Int {
      val lutTextureId =
          GlUtil.createTexture(
              bitmap.width, bitmap.height, /* useHighPrecisionColorComponents= */ false)
      GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, /* level= */ 0, bitmap, /* border= */ 0)
      GlUtil.checkGlError()
      return lutTextureId
    }
  }
}
