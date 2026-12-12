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
import android.opengl.GLES20
import android.util.Pair
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.FrameProcessingException
import com.google.android.exoplayer2.util.GlProgram
import com.google.android.exoplayer2.util.GlUtil

/** Applies a [ColorLut] to each frame in the fragment shader. */
internal class ColorLutProcessor @Throws(FrameProcessingException::class) constructor(
    context: Context,
    private val colorLut: ColorLut,
    useHdr: Boolean
) : SingleFrameGlTextureProcessor(useHdr) {

  private val glProgram: GlProgram

  init {
    checkArgument(!useHdr, "LutProcessor does not support HDR colors.")

    try {
      glProgram = GlProgram(context, VERTEX_SHADER_PATH, FRAGMENT_SHADER_PATH)
    } catch (e: Exception) {
      throw FrameProcessingException(e)
    }

    glProgram.setBufferAttribute(
        "aFramePosition",
        GlUtil.normalizedCoordinateBounds,
        GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)

    val identityMatrix = GlUtil.create4x4IdentityMatrix()
    glProgram.setFloatsUniform("uTransformationMatrix", identityMatrix)
    glProgram.setFloatsUniform("uTexTransformationMatrix", identityMatrix)
  }

  override fun configure(inputWidth: Int, inputHeight: Int): Pair<Int, Int> {
    return Pair.create(inputWidth, inputHeight)
  }

  @Throws(FrameProcessingException::class)
  override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
    try {
      glProgram.use()
      glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, /* texUnitIndex= */ 0)
      glProgram.setSamplerTexIdUniform(
          "uColorLut", colorLut.getLutTextureId(presentationTimeUs), /* texUnitIndex= */ 1)
      glProgram.setFloatUniform("uColorLutLength", colorLut.getLength(presentationTimeUs).toFloat())
      glProgram.bindAttributesAndUniforms()

      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, /* first= */ 0, /* count= */ 4)
    } catch (e: GlUtil.GlException) {
      throw FrameProcessingException(e)
    }
  }

  @Throws(FrameProcessingException::class)
  override fun release() {
    super.release()
    try {
      colorLut.release()
      glProgram.delete()
    } catch (e: GlUtil.GlException) {
      throw FrameProcessingException(e)
    }
  }

  companion object {
    private const val VERTEX_SHADER_PATH = "shaders/vertex_shader_transformation_es2.glsl"
    private const val FRAGMENT_SHADER_PATH = "shaders/fragment_shader_lut_es2.glsl"
  }
}
