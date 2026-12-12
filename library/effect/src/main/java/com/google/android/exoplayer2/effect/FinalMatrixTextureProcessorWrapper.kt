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
import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.util.Pair
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.annotation.GuardedBy
import androidx.annotation.WorkerThread
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.Assertions.checkStateNotNull
import com.google.android.exoplayer2.util.DebugViewProvider
import com.google.android.exoplayer2.util.FrameProcessingException
import com.google.android.exoplayer2.util.FrameProcessor
import com.google.android.exoplayer2.util.GlUtil
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.SurfaceInfo
import com.google.android.exoplayer2.util.Util
import com.google.android.exoplayer2.video.ColorInfo
import com.google.common.collect.ImmutableList
import java.util.Queue
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Wrapper around a [GlTextureProcessor] that writes to the provided output surface and optional debug surface view.
 */
internal class FinalMatrixTextureProcessorWrapper(
    private val context: Context,
    private val eglDisplay: EGLDisplay,
    private val eglContext: EGLContext,
    private val matrixTransformations: ImmutableList<GlMatrixTransformation>,
    private val rgbMatrices: ImmutableList<RgbMatrix>,
    private val frameProcessorListener: FrameProcessor.Listener,
    private val debugViewProvider: DebugViewProvider,
    private val sampleFromExternalTexture: Boolean,
    private val colorInfo: ColorInfo,
    private val releaseFramesAutomatically: Boolean
) : ExternalTextureProcessor {

  private val textureTransformMatrix: FloatArray = GlUtil.create4x4IdentityMatrix()
  private val streamOffsetUsQueue: Queue<Long> = ConcurrentLinkedQueue()
  private val availableFrames: Queue<Pair<TextureInfo, Long>> = ConcurrentLinkedQueue()

  private var inputWidth = 0
  private var inputHeight = 0
  private var matrixTextureProcessor: MatrixTextureProcessor? = null
  private var debugSurfaceViewWrapper: SurfaceViewWrapper? = null
  private var inputListener: GlTextureProcessor.InputListener = object : GlTextureProcessor.InputListener {}
  private var outputSizeBeforeSurfaceTransformation: Pair<Int, Int>? = null
  private var debugSurfaceView: SurfaceView? = null

  @Volatile
  private var outputSizeOrRotationChanged = false

  @GuardedBy("this")
  private var outputSurfaceInfo: SurfaceInfo? = null

  @GuardedBy("this")
  private var outputEglSurface: EGLSurface? = null

  override fun setInputListener(inputListener: GlTextureProcessor.InputListener?) {
    this.inputListener = inputListener ?: object : GlTextureProcessor.InputListener {}
    this.inputListener.onReadyToAcceptInputFrame()
  }

  override fun setOutputListener(outputListener: GlTextureProcessor.OutputListener?) {
    throw UnsupportedOperationException()
  }

  override fun setErrorListener(errorListener: GlTextureProcessor.ErrorListener?) {
    throw UnsupportedOperationException()
  }

  override fun queueInputFrame(inputTexture: TextureInfo?, presentationTimeUs: Long) {
    val inputTex = checkNotNull(inputTexture)
    val streamOffsetUs = checkStateNotNull(streamOffsetUsQueue.peek(), "No input stream specified.")!!
    val offsetPresentationTimeUs = presentationTimeUs + streamOffsetUs
    frameProcessorListener.onOutputFrameAvailable(offsetPresentationTimeUs)
    if (releaseFramesAutomatically) {
      renderFrameToSurfaces(
          inputTex, presentationTimeUs, /* releaseTimeNs= */ offsetPresentationTimeUs * 1000)
    } else {
      availableFrames.add(Pair.create(inputTex, presentationTimeUs))
    }
    inputListener.onReadyToAcceptInputFrame()
  }

  override fun releaseOutputFrame(outputTexture: TextureInfo?) {
    throw UnsupportedOperationException()
  }

  @WorkerThread
  fun releaseOutputFrame(releaseTimeNs: Long) {
    checkState(!releaseFramesAutomatically)
    val oldestAvailableFrame = availableFrames.remove()
    renderFrameToSurfaces(
        /* inputTexture= */ oldestAvailableFrame.first,
        /* presentationTimeUs= */ oldestAvailableFrame.second,
        releaseTimeNs)
  }

  override fun signalEndOfCurrentInputStream() {
    checkState(!streamOffsetUsQueue.isEmpty(), "No input stream to end.")

    streamOffsetUsQueue.remove()
    if (streamOffsetUsQueue.isEmpty()) {
      frameProcessorListener.onFrameProcessingEnded()
    }
  }

  @WorkerThread
  @Throws(FrameProcessingException::class)
  override fun release() {
    matrixTextureProcessor?.release()
  }

  override fun setTextureTransformMatrix(textureTransformMatrix: FloatArray?) {
    val mat = checkNotNull(textureTransformMatrix)
    System.arraycopy(
        mat,
        0,
        this.textureTransformMatrix,
        0,
        mat.size)

    matrixTextureProcessor?.setTextureTransformMatrix(mat)
  }

  fun appendStream(streamOffsetUs: Long) {
    streamOffsetUsQueue.add(streamOffsetUs)
  }

  @Synchronized
  fun setOutputSurfaceInfo(outputSurfaceInfo: SurfaceInfo?) {
    if (!Util.areEqual(this.outputSurfaceInfo, outputSurfaceInfo)) {
      val currentInfo = this.outputSurfaceInfo
      if (outputSurfaceInfo != null && currentInfo != null && currentInfo.surface != outputSurfaceInfo.surface) {
        this.outputEglSurface = null
      }
      outputSizeOrRotationChanged =
          currentInfo == null ||
              outputSurfaceInfo == null ||
              currentInfo.width != outputSurfaceInfo.width ||
              currentInfo.height != outputSurfaceInfo.height ||
              currentInfo.orientationDegrees != outputSurfaceInfo.orientationDegrees
      this.outputSurfaceInfo = outputSurfaceInfo
    }
  }

  private fun renderFrameToSurfaces(
      inputTexture: TextureInfo, presentationTimeUs: Long, releaseTimeNs: Long
  ) {
    try {
      maybeRenderFrameToOutputSurface(inputTexture, presentationTimeUs, releaseTimeNs)
    } catch (e: Exception) {
      if (e is FrameProcessingException || e is GlUtil.GlException) {
        frameProcessorListener.onFrameProcessingError(
            FrameProcessingException.from(e, presentationTimeUs))
      } else {
        throw e
      }
    }
    maybeRenderFrameToDebugSurface(inputTexture, presentationTimeUs)
    inputListener.onInputFrameProcessed(inputTexture)
  }

  @Synchronized
  @Throws(FrameProcessingException::class, GlUtil.GlException::class)
  private fun maybeRenderFrameToOutputSurface(
      inputTexture: TextureInfo, presentationTimeUs: Long, releaseTimeNs: Long
  ) {
    if (releaseTimeNs == FrameProcessor.DROP_OUTPUT_FRAME ||
        !ensureConfigured(inputTexture.width, inputHeight = inputTexture.height)) {
      return
    }

    val outEglSurface = outputEglSurface!!
    val outSurfaceInfo = outputSurfaceInfo!!
    val processor = matrixTextureProcessor!!

    GlUtil.focusEglSurface(
        eglDisplay,
        eglContext,
        outEglSurface,
        outSurfaceInfo.width,
        outSurfaceInfo.height)
    GlUtil.clearOutputFrame()
    processor.drawFrame(inputTexture.texId, presentationTimeUs)

    EGLExt.eglPresentationTimeANDROID(
        eglDisplay,
        outEglSurface,
        if (releaseTimeNs == FrameProcessor.RELEASE_OUTPUT_FRAME_IMMEDIATELY)
          System.nanoTime()
        else releaseTimeNs)
    EGL14.eglSwapBuffers(eglDisplay, outEglSurface)
  }

  @Synchronized
  @Throws(FrameProcessingException::class, GlUtil.GlException::class)
  private fun ensureConfigured(inputWidth: Int, inputHeight: Int): Boolean {
    if (this.inputWidth != inputWidth ||
        this.inputHeight != inputHeight ||
        this.outputSizeBeforeSurfaceTransformation == null) {
      this.inputWidth = inputWidth
      this.inputHeight = inputHeight
      val outputSize = MatrixUtils.configureAndGetOutputSize(inputWidth, inputHeight, matrixTransformations)
      if (!Util.areEqual(this.outputSizeBeforeSurfaceTransformation, outputSize)) {
        this.outputSizeBeforeSurfaceTransformation = outputSize
        frameProcessorListener.onOutputSizeChanged(
            outputSize.first,
            outputSize.second)
      }
    }

    val currentSurfaceInfo = outputSurfaceInfo
    if (currentSurfaceInfo == null) {
      matrixTextureProcessor?.release()
      matrixTextureProcessor = null
      outputEglSurface = null
      return false
    }

    var outEglSurface = this.outputEglSurface
    if (outEglSurface == null) {
      val colorInfoIsHdr = ColorInfo.isTransferHdr(colorInfo)

      outEglSurface = GlUtil.getEglSurface(
          eglDisplay,
          currentSurfaceInfo.surface,
          if (colorInfoIsHdr)
            GlUtil.EGL_CONFIG_ATTRIBUTES_RGBA_1010102
          else GlUtil.EGL_CONFIG_ATTRIBUTES_RGBA_8888)

      val debugView = debugViewProvider.getDebugPreviewSurfaceView(
          currentSurfaceInfo.width, currentSurfaceInfo.height)
      if (debugView != null && !Util.areEqual(this.debugSurfaceView, debugView)) {
        debugSurfaceViewWrapper =
            SurfaceViewWrapper(eglDisplay, eglContext, colorInfoIsHdr, debugView)
      }
      this.debugSurfaceView = debugView
    }

    if (matrixTextureProcessor != null && outputSizeOrRotationChanged) {
      matrixTextureProcessor!!.release()
      matrixTextureProcessor = null
      outputSizeOrRotationChanged = false
    }
    if (matrixTextureProcessor == null) {
      matrixTextureProcessor = createMatrixTextureProcessorForOutputSurface(currentSurfaceInfo)
    }

    this.outputSurfaceInfo = currentSurfaceInfo
    this.outputEglSurface = outEglSurface
    return true
  }

  @Throws(FrameProcessingException::class)
  private fun createMatrixTextureProcessorForOutputSurface(
      outputSurfaceInfo: SurfaceInfo
  ): MatrixTextureProcessor {
    val matrixTransformationListBuilder =
        ImmutableList.Builder<GlMatrixTransformation>().addAll(matrixTransformations)
    if (outputSurfaceInfo.orientationDegrees != 0) {
      matrixTransformationListBuilder.add(
          ScaleToFitTransformation.Builder()
              .setRotationDegrees(outputSurfaceInfo.orientationDegrees.toFloat())
              .build())
    }
    matrixTransformationListBuilder.add(
        Presentation.createForWidthAndHeight(
            outputSurfaceInfo.width, outputSurfaceInfo.height, Presentation.LAYOUT_SCALE_TO_FIT))

    val expandedMatrixTransformations = matrixTransformationListBuilder.build()
    val processor = if (sampleFromExternalTexture) {
      MatrixTextureProcessor.createWithExternalSamplerApplyingEotfThenOetf(
          context, expandedMatrixTransformations, rgbMatrices, colorInfo)
    } else {
      MatrixTextureProcessor.createApplyingOetf(
          context, expandedMatrixTransformations, rgbMatrices, colorInfo)
    }

    processor.setTextureTransformMatrix(textureTransformMatrix)
    val outputSize = processor.configure(inputWidth, inputHeight)
    checkState(outputSize.first == outputSurfaceInfo.width)
    checkState(outputSize.second == outputSurfaceInfo.height)
    return processor
  }

  private fun maybeRenderFrameToDebugSurface(inputTexture: TextureInfo, presentationTimeUs: Long) {
    val wrapper = debugSurfaceViewWrapper
    val processor = matrixTextureProcessor
    if (wrapper == null || processor == null) {
      return
    }

    try {
      wrapper.maybeRenderToSurfaceView {
        GlUtil.clearOutputFrame()
        processor.drawFrame(inputTexture.texId, presentationTimeUs)
      }
    } catch (e: Exception) {
      if (e is FrameProcessingException || e is GlUtil.GlException) {
        Log.d(TAG, "Error rendering to debug preview", e)
      } else {
        throw e
      }
    }
  }

  private class SurfaceViewWrapper(
      private val eglDisplay: EGLDisplay,
      private val eglContext: EGLContext,
      private val useHdr: Boolean,
      surfaceView: SurfaceView
  ) : SurfaceHolder.Callback {

    @GuardedBy("this")
    private var surface: Surface? = null

    @GuardedBy("this")
    private var eglSurface: EGLSurface? = null

    private var width: Int = 0
    private var height: Int = 0

    init {
      surfaceView.holder.addCallback(this)
      surface = surfaceView.holder.surface
      width = surfaceView.width
      height = surfaceView.height
    }

    @Synchronized
    @Throws(GlUtil.GlException::class, FrameProcessingException::class)
    fun maybeRenderToSurfaceView(renderingTask: FrameProcessingTask) {
      val surf = surface ?: return

      if (eglSurface == null) {
        eglSurface = GlUtil.getEglSurface(
            eglDisplay,
            surf,
            if (useHdr)
              GlUtil.EGL_CONFIG_ATTRIBUTES_RGBA_1010102
            else GlUtil.EGL_CONFIG_ATTRIBUTES_RGBA_8888)
      }
      val eglSurf = eglSurface!!
      GlUtil.focusEglSurface(eglDisplay, eglContext, eglSurf, width, height)
      renderingTask.run()
      EGL14.eglSwapBuffers(eglDisplay, eglSurf)
      GLES20.glFinish()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {}

    @Synchronized
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
      this.width = width
      this.height = height
      val newSurface = holder.surface
      if (surface == null || surface != newSurface) {
        surface = newSurface
        eglSurface = null
      }
    }

    @Synchronized
    override fun surfaceDestroyed(holder: SurfaceHolder) {
      surface = null
      eglSurface = null
      width = C.LENGTH_UNSET
      height = C.LENGTH_UNSET
    }
  }

  companion object {
    private const val TAG = "FinalProcessorWrapper"
  }
}
