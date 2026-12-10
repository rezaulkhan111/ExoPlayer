/*
 * Copyright (C) 2016 The Android Open Source Project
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
package com.google.android.exoplayer2.video

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.util.AttributeSet
import com.google.android.exoplayer2.decoder.VideoDecoderOutputBuffer
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.GlProgram
import com.google.android.exoplayer2.util.GlUtil
import com.google.android.exoplayer2.util.Log
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * GLSurfaceView implementing [VideoDecoderOutputBufferRenderer] for rendering [VideoDecoderOutputBuffer]s.
 *
 * <p>This view is intended for use only with decoders that produce [VideoDecoderOutputBuffer]s. For other
 * use cases a [android.view.SurfaceView] or [android.view.TextureView] should be used instead.
 */
class VideoDecoderGLSurfaceView @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null,
) : GLSurfaceView(context, attrs), VideoDecoderOutputBufferRenderer {

  private val renderer: Renderer

  init {
    renderer = Renderer(/* surfaceView= */ this)
    setPreserveEGLContextOnPause(true)
    setEGLContextClientVersion(2)
    setRenderer(renderer)
    setRenderMode(RENDERMODE_WHEN_DIRTY)
  }

  override fun setOutputBuffer(outputBuffer: VideoDecoderOutputBuffer?) {
    renderer.setOutputBuffer(outputBuffer)
  }

  /** @deprecated This class implements [VideoDecoderOutputBufferRenderer] directly. */
  @Deprecated("This class implements VideoDecoderOutputBufferRenderer directly.")
  fun getVideoDecoderOutputBufferRenderer(): VideoDecoderOutputBufferRenderer {
    return this
  }

  private class Renderer(private val surfaceView: GLSurfaceView) : GLSurfaceView.Renderer {

    private val yuvTextures: IntArray = IntArray(3)
    private val texLocations: IntArray = IntArray(3)
    private val previousWidths: IntArray = IntArray(3) { -1 }
    private val previousStrides: IntArray = IntArray(3) { -1 }
    private val pendingOutputBufferReference: AtomicReference<VideoDecoderOutputBuffer?> =
      AtomicReference()

    // Kept in field rather than a local variable in order not to get garbage collected before
    // glDrawArrays uses it.
    private val textureCoords: Array<FloatBuffer?> = arrayOfNulls(3)

    private var program: GlProgram? = null
    private var colorMatrixLocation: Int = 0

    // Accessed only from the GL thread.
    private var renderedOutputBuffer: VideoDecoderOutputBuffer? = null

    override fun onSurfaceCreated(unused: GL10?, config: EGLConfig?) {
      try {
        val program = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        this.program = program
        val posLocation = program.getAttributeArrayLocationAndEnable("in_pos")
        GLES20.glVertexAttribPointer(
          posLocation,
          2,
          GLES20.GL_FLOAT,
          /* normalized= */ false,
          /* stride= */ 0,
          TEXTURE_VERTICES
        )
        texLocations[0] = program.getAttributeArrayLocationAndEnable("in_tc_y")
        texLocations[1] = program.getAttributeArrayLocationAndEnable("in_tc_u")
        texLocations[2] = program.getAttributeArrayLocationAndEnable("in_tc_v")
        colorMatrixLocation = program.getUniformLocation("mColorConversion")
        GlUtil.checkGlError()
        setupTextures()
        GlUtil.checkGlError()
      } catch (e: GlUtil.GlException) {
        Log.e(TAG, "Failed to set up the textures and program", e)
      }
    }

    override fun onSurfaceChanged(unused: GL10?, width: Int, height: Int) {
      GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(unused: GL10?) {
      val pendingOutputBuffer = pendingOutputBufferReference.getAndSet(/* newValue= */ null)
      if (pendingOutputBuffer == null && renderedOutputBuffer == null) {
        // There is no output buffer to render at the moment.
        return
      }
      if (pendingOutputBuffer != null) {
        renderedOutputBuffer?.release()
        renderedOutputBuffer = pendingOutputBuffer
      }

      val outputBuffer = checkNotNull(renderedOutputBuffer)!!

      // Set color matrix. Assume BT709 if the color space is unknown.
      var colorConversion = kColorConversion709
      when (outputBuffer.colorspace) {
        VideoDecoderOutputBuffer.COLORSPACE_BT601 -> colorConversion = kColorConversion601
        VideoDecoderOutputBuffer.COLORSPACE_BT2020 -> colorConversion = kColorConversion2020
        VideoDecoderOutputBuffer.COLORSPACE_BT709 -> {}
        else -> {}
      }
      GLES20.glUniformMatrix3fv(
        colorMatrixLocation,
        1,
        false,
        colorConversion,
        0
      )

      val yuvStrides = checkNotNull(outputBuffer.yuvStrides)!!
      val yuvPlanes = checkNotNull(outputBuffer.yuvPlanes)!!

      for (i in 0 until 3) {
        val h = if (i == 0) outputBuffer.height else (outputBuffer.height + 1) / 2
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTextures[i])
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(
          GLES20.GL_TEXTURE_2D,
          0,
          GLES20.GL_LUMINANCE,
          yuvStrides[i],
          h,
          0,
          GLES20.GL_LUMINANCE,
          GLES20.GL_UNSIGNED_BYTE,
          yuvPlanes[i]
        )
      }

      val widths = IntArray(3)
      widths[0] = outputBuffer.width
      // TODO(b/142097774): Handle streams where chroma channels are not stored at half width and
      // height compared to the luma channel. U and V planes are being stored at half width compared
      // to Y.
      widths[1] = (widths[0] + 1) / 2
      widths[2] = widths[1]
      for (i in 0 until 3) {
        // Set cropping of stride if either width or stride has changed.
        if (previousWidths[i] != widths[i] || previousStrides[i] != yuvStrides[i]) {
          Assertions.checkState(yuvStrides[i] != 0)
          val widthRatio = widths[i].toFloat() / yuvStrides[i]
          // These buffers are consumed during each call to glDrawArrays. They need to be member
          // variables rather than local variables in order not to get garbage collected.
          textureCoords[i] =
            GlUtil.createBuffer(
              floatArrayOf(0.0f, 0.0f, 0.0f, 1.0f, widthRatio, 0.0f, widthRatio, 1.0f)
            )
          GLES20.glVertexAttribPointer(
            texLocations[i],
            2,
            GLES20.GL_FLOAT,
            false,
            0,
            textureCoords[i]
          )
          previousWidths[i] = widths[i]
          previousStrides[i] = yuvStrides[i]
        }
      }

      GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
      try {
        GlUtil.checkGlError()
      } catch (e: GlUtil.GlException) {
        Log.e(TAG, "Failed to draw a frame", e)
      }
    }

    fun setOutputBuffer(outputBuffer: VideoDecoderOutputBuffer?) {
      val oldPendingOutputBuffer = pendingOutputBufferReference.getAndSet(outputBuffer)
      oldPendingOutputBuffer?.release()
      surfaceView.requestRender()
    }

    private fun setupTextures() {
      try {
        val glProgram = checkNotNull(program)!!
        GLES20.glGenTextures(3, yuvTextures, 0)
        for (i in 0 until 3) {
          GLES20.glUniform1i(glProgram.getUniformLocation(TEXTURE_UNIFORMS[i]), i)
          GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i)
          GlUtil.bindTexture(GLES20.GL_TEXTURE_2D, yuvTextures[i])
        }
        GlUtil.checkGlError()
      } catch (e: GlUtil.GlException) {
        Log.e(TAG, "Failed to set up the textures", e)
      }
    }
  }

  companion object {
    private const val TAG = "VideoDecoderGLSV"

    private val kColorConversion601 = floatArrayOf(
      1.164f, 1.164f, 1.164f,
      0.0f, -0.392f, 2.017f,
      1.596f, -0.813f, 0.0f,
    )

    private val kColorConversion709 = floatArrayOf(
      1.164f, 1.164f, 1.164f,
      0.0f, -0.213f, 2.112f,
      1.793f, -0.533f, 0.0f,
    )

    private val kColorConversion2020 = floatArrayOf(
      1.168f, 1.168f, 1.168f,
      0.0f, -0.188f, 2.148f,
      1.683f, -0.652f, 0.0f,
    )

    private const val VERTEX_SHADER =
      "varying vec2 interp_tc_y;\n" +
        "varying vec2 interp_tc_u;\n" +
        "varying vec2 interp_tc_v;\n" +
        "attribute vec4 in_pos;\n" +
        "attribute vec2 in_tc_y;\n" +
        "attribute vec2 in_tc_u;\n" +
        "attribute vec2 in_tc_v;\n" +
        "void main() {\n" +
        "  gl_Position = in_pos;\n" +
        "  interp_tc_y = in_tc_y;\n" +
        "  interp_tc_u = in_tc_u;\n" +
        "  interp_tc_v = in_tc_v;\n" +
        "}\n"

    private val TEXTURE_UNIFORMS = arrayOf("y_tex", "u_tex", "v_tex")

    private const val FRAGMENT_SHADER =
      "precision mediump float;\n" +
        "varying vec2 interp_tc_y;\n" +
        "varying vec2 interp_tc_u;\n" +
        "varying vec2 interp_tc_v;\n" +
        "uniform sampler2D y_tex;\n" +
        "uniform sampler2D u_tex;\n" +
        "uniform sampler2D v_tex;\n" +
        "uniform mat3 mColorConversion;\n" +
        "void main() {\n" +
        "  vec3 yuv;\n" +
        "  yuv.x = texture2D(y_tex, interp_tc_y).r - 0.0625;\n" +
        "  yuv.y = texture2D(u_tex, interp_tc_u).r - 0.5;\n" +
        "  yuv.z = texture2D(v_tex, interp_tc_v).r - 0.5;\n" +
        "  gl_FragColor = vec4(mColorConversion * yuv, 1.0);\n" +
        "}\n"

    private val TEXTURE_VERTICES: FloatBuffer =
      GlUtil.createBuffer(floatArrayOf(-1.0f, 1.0f, -1.0f, -1.0f, 1.0f, 1.0f, 1.0f, -1.0f))
  }
}
