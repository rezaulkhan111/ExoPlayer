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
import android.opengl.Matrix
import android.util.Pair
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.FrameProcessingException
import com.google.android.exoplayer2.util.GlProgram
import com.google.android.exoplayer2.util.GlUtil
import com.google.android.exoplayer2.video.ColorInfo
import com.google.common.collect.ImmutableList
import java.util.Arrays

/**
 * Applies a sequence of [GlMatrixTransformation]s in the vertex shader and
 * a sequence of [RgbMatrix]s in the fragment shader.
 */
internal class MatrixTextureProcessor private constructor(
    private val glProgram: GlProgram,
    private val matrixTransformations: ImmutableList<GlMatrixTransformation>,
    private val rgbMatrices: ImmutableList<RgbMatrix>,
    private val useHdr: Boolean
) : SingleFrameGlTextureProcessor(useHdr), ExternalTextureProcessor {

  private val transformationMatrixCache: Array<FloatArray> = Array(matrixTransformations.size) { FloatArray(16) }
  private val rgbMatrixCache: Array<FloatArray> = Array(rgbMatrices.size) { FloatArray(16) }
  private val compositeTransformationMatrixArray: FloatArray = GlUtil.create4x4IdentityMatrix()
  private val compositeRgbMatrixArray: FloatArray = GlUtil.create4x4IdentityMatrix()
  private val tempResultMatrix: FloatArray = FloatArray(16)

  private var visiblePolygon: ImmutableList<FloatArray> = NDC_SQUARE

  override fun setTextureTransformMatrix(textureTransformMatrix: FloatArray?) {
    glProgram.setFloatsUniform("uTexTransformationMatrix", textureTransformMatrix!!)
  }

  override fun configure(inputWidth: Int, inputHeight: Int): Pair<Int, Int> {
    return MatrixUtils.configureAndGetOutputSize(inputWidth, inputHeight, matrixTransformations)
  }

  @Throws(FrameProcessingException::class)
  override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
    updateCompositeRgbaMatrixArray(presentationTimeUs)
    updateCompositeTransformationMatrixAndVisiblePolygon(presentationTimeUs)
    if (visiblePolygon.size < 3) {
      return
    }

    try {
      glProgram.use()
      glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, /* texUnitIndex= */ 0)
      glProgram.setFloatsUniform("uTransformationMatrix", compositeTransformationMatrixArray)
      glProgram.setFloatsUniform("uRgbMatrix", compositeRgbMatrixArray)
      glProgram.setBufferAttribute(
          "aFramePosition",
          GlUtil.createVertexBuffer(visiblePolygon),
          GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
      glProgram.bindAttributesAndUniforms()
      GLES20.glDrawArrays(
          GLES20.GL_TRIANGLE_FAN, /* first= */ 0, /* count= */ visiblePolygon.size)
      GlUtil.checkGlError()
    } catch (e: GlUtil.GlException) {
      throw FrameProcessingException(e, presentationTimeUs)
    }
  }

  @Throws(FrameProcessingException::class)
  override fun release() {
    super.release()
    try {
      glProgram.delete()
    } catch (e: GlUtil.GlException) {
      throw FrameProcessingException(e)
    }
  }

  private fun updateCompositeTransformationMatrixAndVisiblePolygon(presentationTimeUs: Long) {
    val matricesAtPresentationTime = Array(matrixTransformations.size) { FloatArray(16) }
    for (i in 0 until matrixTransformations.size) {
      matricesAtPresentationTime[i] = matrixTransformations[i].getGlMatrixArray(presentationTimeUs)!!
    }

    if (!updateMatrixCache(transformationMatrixCache, matricesAtPresentationTime)) {
      return
    }

    GlUtil.setToIdentity(compositeTransformationMatrixArray)
    visiblePolygon = NDC_SQUARE
    for (transformationMatrix in transformationMatrixCache) {
      Matrix.multiplyMM(
          tempResultMatrix,
          0,
          transformationMatrix,
          0,
          compositeTransformationMatrixArray,
          0)
      System.arraycopy(
          tempResultMatrix,
          0,
          compositeTransformationMatrixArray,
          0,
          tempResultMatrix.size)
      visiblePolygon =
          MatrixUtils.clipConvexPolygonToNdcRange(
              MatrixUtils.transformPoints(transformationMatrix, visiblePolygon))
      if (visiblePolygon.size < 3) {
        return
      }
    }
    Matrix.invertM(
        tempResultMatrix,
        0,
        compositeTransformationMatrixArray,
        0)
    visiblePolygon = MatrixUtils.transformPoints(tempResultMatrix, visiblePolygon)
  }

  private fun updateCompositeRgbaMatrixArray(presentationTimeUs: Long) {
    val matricesCurrTimestamp = Array(rgbMatrices.size) { FloatArray(16) }
    for (i in 0 until rgbMatrices.size) {
      matricesCurrTimestamp[i] = rgbMatrices[i].getMatrix(presentationTimeUs, useHdr)!!
    }

    if (!updateMatrixCache(rgbMatrixCache, matricesCurrTimestamp)) {
      return
    }

    for (i in 0 until rgbMatrices.size) {
      Matrix.multiplyMM(
          tempResultMatrix,
          0,
          rgbMatrices[i].getMatrix(presentationTimeUs, useHdr),
          0,
          compositeRgbMatrixArray,
          0)
      System.arraycopy(
          tempResultMatrix,
          0,
          compositeRgbMatrixArray,
          0,
          tempResultMatrix.size)
    }
  }

  companion object {

    private const val VERTEX_SHADER_TRANSFORMATION_PATH =
        "shaders/vertex_shader_transformation_es2.glsl"
    private const val VERTEX_SHADER_TRANSFORMATION_ES3_PATH =
        "shaders/vertex_shader_transformation_es3.glsl"
    private const val FRAGMENT_SHADER_TRANSFORMATION_PATH =
        "shaders/fragment_shader_transformation_es2.glsl"
    private const val FRAGMENT_SHADER_OETF_ES3_PATH =
        "shaders/fragment_shader_oetf_es3.glsl"
    private const val FRAGMENT_SHADER_TRANSFORMATION_SDR_OETF_ES2_PATH =
        "shaders/fragment_shader_transformation_sdr_oetf_es2.glsl"
    private const val FRAGMENT_SHADER_TRANSFORMATION_EXTERNAL_YUV_ES3_PATH =
        "shaders/fragment_shader_transformation_external_yuv_es3.glsl"
    private const val FRAGMENT_SHADER_TRANSFORMATION_SDR_EXTERNAL_PATH =
        "shaders/fragment_shader_transformation_sdr_external_es2.glsl"

    private val NDC_SQUARE =
        ImmutableList.of(
            floatArrayOf(-1f, -1f, 0f, 1f),
            floatArrayOf(-1f, 1f, 0f, 1f),
            floatArrayOf(1f, 1f, 0f, 1f),
            floatArrayOf(1f, -1f, 0f, 1f)
        )

    private val BT2020_FULL_RANGE_YUV_TO_RGB_COLOR_TRANSFORM_MATRIX = floatArrayOf(
        1.0000f, 1.0000f, 1.0000f,
        0.0000f, -0.1646f, 1.8814f,
        1.4746f, -0.5714f, 0.0000f
    )

    private val BT2020_LIMITED_RANGE_YUV_TO_RGB_COLOR_TRANSFORM_MATRIX = floatArrayOf(
        1.1689f, 1.1689f, 1.1689f,
        0.0000f, -0.1881f, 2.1502f,
        1.6853f, -0.6530f, 0.0000f
    )

    @JvmStatic
    @Throws(FrameProcessingException::class)
    fun create(
        context: Context,
        matrixTransformations: List<GlMatrixTransformation>,
        rgbMatrices: List<RgbMatrix>,
        useHdr: Boolean
    ): MatrixTextureProcessor {
      val glProgram =
          createGlProgram(
              context, VERTEX_SHADER_TRANSFORMATION_PATH, FRAGMENT_SHADER_TRANSFORMATION_PATH)

      return MatrixTextureProcessor(
          glProgram,
          ImmutableList.copyOf(matrixTransformations),
          ImmutableList.copyOf(rgbMatrices),
          useHdr)
    }

    @JvmStatic
    @Throws(FrameProcessingException::class)
    fun createWithExternalSamplerApplyingEotf(
        context: Context,
        matrixTransformations: List<GlMatrixTransformation>,
        rgbMatrices: List<RgbMatrix>,
        electricalColorInfo: ColorInfo
    ): MatrixTextureProcessor {
      val useHdr = ColorInfo.isTransferHdr(electricalColorInfo)
      val vertexShaderFilePath =
          if (useHdr) VERTEX_SHADER_TRANSFORMATION_ES3_PATH else VERTEX_SHADER_TRANSFORMATION_PATH
      val fragmentShaderFilePath =
          if (useHdr)
            FRAGMENT_SHADER_TRANSFORMATION_EXTERNAL_YUV_ES3_PATH
          else FRAGMENT_SHADER_TRANSFORMATION_SDR_EXTERNAL_PATH
      val glProgram = createGlProgram(context, vertexShaderFilePath, fragmentShaderFilePath)

      if (useHdr) {
        if (!GlUtil.isYuvTargetExtensionSupported) {
          throw FrameProcessingException(
              "The EXT_YUV_target extension is required for HDR editing input.")
        }
        glProgram.setFloatsUniform(
            "uYuvToRgbColorTransform",
            if (electricalColorInfo.colorRange == C.COLOR_RANGE_FULL)
              BT2020_FULL_RANGE_YUV_TO_RGB_COLOR_TRANSFORM_MATRIX
            else BT2020_LIMITED_RANGE_YUV_TO_RGB_COLOR_TRANSFORM_MATRIX)

        val colorTransfer = electricalColorInfo.colorTransfer
        checkArgument(
            colorTransfer == C.COLOR_TRANSFER_HLG || colorTransfer == C.COLOR_TRANSFER_ST2084)
        glProgram.setIntUniform("uEotfColorTransfer", colorTransfer)
      } else {
        glProgram.setIntUniform("uApplyOetf", 0)
      }

      return MatrixTextureProcessor(
          glProgram,
          ImmutableList.copyOf(matrixTransformations),
          ImmutableList.copyOf(rgbMatrices),
          useHdr)
    }

    @JvmStatic
    @Throws(FrameProcessingException::class)
    fun createApplyingOetf(
        context: Context,
        matrixTransformations: List<GlMatrixTransformation>,
        rgbMatrices: List<RgbMatrix>,
        electricalColorInfo: ColorInfo
    ): MatrixTextureProcessor {
      val useHdr = ColorInfo.isTransferHdr(electricalColorInfo)
      val vertexShaderFilePath =
          if (useHdr) VERTEX_SHADER_TRANSFORMATION_ES3_PATH else VERTEX_SHADER_TRANSFORMATION_PATH
      val fragmentShaderFilePath =
          if (useHdr) FRAGMENT_SHADER_OETF_ES3_PATH else FRAGMENT_SHADER_TRANSFORMATION_SDR_OETF_ES2_PATH
      val glProgram = createGlProgram(context, vertexShaderFilePath, fragmentShaderFilePath)

      if (useHdr) {
        val colorTransfer = electricalColorInfo.colorTransfer
        checkArgument(
            colorTransfer == C.COLOR_TRANSFER_HLG || colorTransfer == C.COLOR_TRANSFER_ST2084)
        glProgram.setIntUniform("uOetfColorTransfer", colorTransfer)
      }

      return MatrixTextureProcessor(
          glProgram,
          ImmutableList.copyOf(matrixTransformations),
          ImmutableList.copyOf(rgbMatrices),
          useHdr)
    }

    @JvmStatic
    @Throws(FrameProcessingException::class)
    fun createWithExternalSamplerApplyingEotfThenOetf(
        context: Context,
        matrixTransformations: List<GlMatrixTransformation>,
        rgbMatrices: List<RgbMatrix>,
        electricalColorInfo: ColorInfo
    ): MatrixTextureProcessor {
      val useHdr = ColorInfo.isTransferHdr(electricalColorInfo)
      val vertexShaderFilePath =
          if (useHdr) VERTEX_SHADER_TRANSFORMATION_ES3_PATH else VERTEX_SHADER_TRANSFORMATION_PATH
      val fragmentShaderFilePath =
          if (useHdr)
            FRAGMENT_SHADER_TRANSFORMATION_EXTERNAL_YUV_ES3_PATH
          else FRAGMENT_SHADER_TRANSFORMATION_SDR_EXTERNAL_PATH
      val glProgram = createGlProgram(context, vertexShaderFilePath, fragmentShaderFilePath)

      if (useHdr) {
        if (!GlUtil.isYuvTargetExtensionSupported) {
          throw FrameProcessingException(
              "The EXT_YUV_target extension is required for HDR editing input.")
        }
        glProgram.setFloatsUniform(
            "uYuvToRgbColorTransform",
            if (electricalColorInfo.colorRange == C.COLOR_RANGE_FULL)
              BT2020_FULL_RANGE_YUV_TO_RGB_COLOR_TRANSFORM_MATRIX
            else BT2020_LIMITED_RANGE_YUV_TO_RGB_COLOR_TRANSFORM_MATRIX)

        glProgram.setIntUniform("uEotfColorTransfer", Format.NO_VALUE)
      } else {
        glProgram.setIntUniform("uApplyOetf", 1)
      }

      return MatrixTextureProcessor(
          glProgram,
          ImmutableList.copyOf(matrixTransformations),
          ImmutableList.copyOf(rgbMatrices),
          useHdr)
    }

    @Throws(FrameProcessingException::class)
    private fun createGlProgram(
        context: Context,
        vertexShaderFilePath: String,
        fragmentShaderFilePath: String
    ): GlProgram {
      val glProgram: GlProgram
      try {
        glProgram = GlProgram(context, vertexShaderFilePath, fragmentShaderFilePath)
      } catch (e: Exception) {
        throw FrameProcessingException(e)
      }

      val identityMatrix = GlUtil.create4x4IdentityMatrix()
      glProgram.setFloatsUniform("uTexTransformationMatrix", identityMatrix)
      return glProgram
    }

    private fun updateMatrixCache(cachedMatrices: Array<FloatArray>, newMatrices: Array<FloatArray>): Boolean {
      var matrixChanged = false
      for (i in 0 until cachedMatrices.size) {
        val cachedMatrix = cachedMatrices[i]
        val newMatrix = newMatrices[i]
        if (!Arrays.equals(cachedMatrix, newMatrix)) {
          checkState(newMatrix.size == 16, "A 4x4 transformation matrix must have 16 elements")
          System.arraycopy(
              newMatrix,
              0,
              cachedMatrix,
              0,
              newMatrix.size)
          matrixChanged = true
        }
      }
      return matrixChanged
    }
  }
}
