/*
 * Copyright 2021 The Android Open Source Project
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
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.view.Surface
import androidx.annotation.WorkerThread
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.Assertions.checkStateNotNull
import com.google.android.exoplayer2.util.DebugViewProvider
import com.google.android.exoplayer2.util.Effect
import com.google.android.exoplayer2.util.FrameInfo
import com.google.android.exoplayer2.util.FrameProcessingException
import com.google.android.exoplayer2.util.FrameProcessor
import com.google.android.exoplayer2.util.GlUtil
import com.google.android.exoplayer2.util.SurfaceInfo
import com.google.android.exoplayer2.util.Util
import com.google.android.exoplayer2.video.ColorInfo
import com.google.common.collect.ImmutableList
import com.google.common.collect.Iterables.getLast
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService

/**
 * A [FrameProcessor] implementation that applies [GlEffect] instances using OpenGL on a
 * background thread.
 */
class GlEffectsFrameProcessor private constructor(
    private val eglDisplay: EGLDisplay,
    private val eglContext: EGLContext,
    private val frameProcessingTaskExecutor: FrameProcessingTaskExecutor,
    textureProcessors: ImmutableList<GlTextureProcessor>,
    private val releaseFramesAutomatically: Boolean
) : FrameProcessor {

  private val inputExternalTextureManager: ExternalTextureManager
  private val inputSurface: Surface
  private val finalTextureProcessorWrapper: FinalMatrixTextureProcessorWrapper
  private val allTextureProcessors: ImmutableList<GlTextureProcessor> = textureProcessors

  private var nextInputFrameInfo: FrameInfo? = null
  private var inputStreamEnded: Boolean = false
  private var previousStreamOffsetUs: Long = C.TIME_UNSET

  init {
    checkState(textureProcessors.isNotEmpty())
    checkState(textureProcessors[0] is ExternalTextureProcessor)
    checkState(getLast(textureProcessors) is FinalMatrixTextureProcessorWrapper)
    val inputExternalTextureProcessor = textureProcessors[0] as ExternalTextureProcessor
    inputExternalTextureManager =
        ExternalTextureManager(inputExternalTextureProcessor, frameProcessingTaskExecutor)
    inputExternalTextureProcessor.setInputListener(inputExternalTextureManager)
    inputSurface = Surface(inputExternalTextureManager.getSurfaceTexture())
    finalTextureProcessorWrapper = getLast(textureProcessors) as FinalMatrixTextureProcessorWrapper
  }

  override fun getInputSurface(): Surface {
    return inputSurface
  }

  override fun setInputFrameInfo(inputFrameInfo: FrameInfo?) {
    val info = checkNotNull(inputFrameInfo)
    val adjustedInfo = adjustForPixelWidthHeightRatio(info)
    nextInputFrameInfo = adjustedInfo

    if (adjustedInfo.streamOffsetUs != previousStreamOffsetUs) {
      finalTextureProcessorWrapper.appendStream(adjustedInfo.streamOffsetUs)
      previousStreamOffsetUs = adjustedInfo.streamOffsetUs
    }
  }

  override fun registerInputFrame() {
    checkState(!inputStreamEnded)
    val info = checkStateNotNull(
        nextInputFrameInfo, "setInputFrameInfo must be called before registering input frames")!!

    inputExternalTextureManager.registerInputFrame(info)
  }

  override fun getPendingInputFrameCount(): Int {
    return inputExternalTextureManager.getPendingFrameCount()
  }

  override fun setOutputSurfaceInfo(outputSurfaceInfo: SurfaceInfo?) {
    finalTextureProcessorWrapper.setOutputSurfaceInfo(outputSurfaceInfo)
  }

  override fun releaseOutputFrame(releaseTimeNs: Long) {
    checkState(
        !releaseFramesAutomatically,
        "Calling this method is not allowed when releaseFramesAutomatically is enabled")
    frameProcessingTaskExecutor.submitWithHighPriority {
      finalTextureProcessorWrapper.releaseOutputFrame(releaseTimeNs)
    }
  }

  override fun signalEndOfInput() {
    checkState(!inputStreamEnded)
    inputStreamEnded = true
    frameProcessingTaskExecutor.submit { inputExternalTextureManager.signalEndOfInput() }
  }

  override fun release() {
    try {
      frameProcessingTaskExecutor.release(
          { releaseTextureProcessorsAndDestroyGlContext() },
          RELEASE_WAIT_TIME_MS)
    } catch (unexpected: InterruptedException) {
      Thread.currentThread().interrupt()
      throw IllegalStateException(unexpected)
    }
    inputExternalTextureManager.release()
    inputSurface.release()
  }

  private fun adjustForPixelWidthHeightRatio(frameInfo: FrameInfo): FrameInfo {
    return if (frameInfo.pixelWidthHeightRatio > 1f) {
      FrameInfo(
          (frameInfo.width * frameInfo.pixelWidthHeightRatio).toInt(),
          frameInfo.height,
          /* pixelWidthHeightRatio= */ 1f,
          frameInfo.streamOffsetUs)
    } else if (frameInfo.pixelWidthHeightRatio < 1f) {
      FrameInfo(
          frameInfo.width,
          (frameInfo.height / frameInfo.pixelWidthHeightRatio).toInt(),
          /* pixelWidthHeightRatio= */ 1f,
          frameInfo.streamOffsetUs)
    } else {
      frameInfo
    }
  }

  @WorkerThread
  @Throws(GlUtil.GlException::class, FrameProcessingException::class)
  private fun releaseTextureProcessorsAndDestroyGlContext() {
    for (i in 0 until allTextureProcessors.size) {
      allTextureProcessors[i].release()
    }
    GlUtil.destroyEglContext(eglDisplay, eglContext)
  }

  /** A factory for [GlEffectsFrameProcessor] instances. */
  class Factory : FrameProcessor.Factory {
    @Throws(FrameProcessingException::class)
    @Suppress("UNCHECKED_CAST")
    override fun create(
        context: Context?,
        listener: FrameProcessor.Listener?,
        effects: List<Effect?>?,
        debugViewProvider: DebugViewProvider?,
        colorInfo: ColorInfo?,
        releaseFramesAutomatically: Boolean
    ): GlEffectsFrameProcessor {
      val ctx = checkNotNull(context)
      val lst = checkNotNull(listener)
      val eff = checkNotNull(effects) as List<Effect>
      val dvp = checkNotNull(debugViewProvider)
      val ci = checkNotNull(colorInfo)

      val singleThreadExecutorService = Util.newSingleThreadExecutor(THREAD_NAME)

      val glFrameProcessorFuture =
          singleThreadExecutorService.submit<GlEffectsFrameProcessor> {
            createOpenGlObjectsAndFrameProcessor(
                ctx,
                lst,
                eff,
                dvp,
                ci,
                releaseFramesAutomatically,
                singleThreadExecutorService)
          }

      return try {
        glFrameProcessorFuture.get()
      } catch (e: ExecutionException) {
        throw FrameProcessingException(e)
      } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw FrameProcessingException(e)
      }
    }
  }

  companion object {
    private const val THREAD_NAME = "Effect:GlThread"
    private const val RELEASE_WAIT_TIME_MS = 100L

    @WorkerThread
    @Throws(GlUtil.GlException::class, FrameProcessingException::class)
    private fun createOpenGlObjectsAndFrameProcessor(
        context: Context,
        listener: FrameProcessor.Listener,
        effects: List<Effect>,
        debugViewProvider: DebugViewProvider,
        colorInfo: ColorInfo,
        releaseFramesAutomatically: Boolean,
        singleThreadExecutorService: ExecutorService
    ): GlEffectsFrameProcessor {
      checkState(Thread.currentThread().name == THREAD_NAME)

      val useHdr = ColorInfo.isTransferHdr(colorInfo)
      val eglDisplay = GlUtil.createEglDisplay()
      val configAttributes =
          if (useHdr) GlUtil.EGL_CONFIG_ATTRIBUTES_RGBA_1010102 else GlUtil.EGL_CONFIG_ATTRIBUTES_RGBA_8888
      val eglContext = GlUtil.createEglContext(eglDisplay, configAttributes)
      GlUtil.createFocusedPlaceholderEglSurface(eglContext, eglDisplay, configAttributes)

      val textureProcessors =
          getGlTextureProcessorsForGlEffects(
              context,
              effects,
              eglDisplay,
              eglContext,
              listener,
              debugViewProvider,
              colorInfo,
              releaseFramesAutomatically)
      val frameProcessingTaskExecutor =
          FrameProcessingTaskExecutor(singleThreadExecutorService, listener)
      chainTextureProcessorsWithListeners(textureProcessors, frameProcessingTaskExecutor, listener)

      return GlEffectsFrameProcessor(
          eglDisplay,
          eglContext,
          frameProcessingTaskExecutor,
          textureProcessors,
          releaseFramesAutomatically)
    }

    @Throws(FrameProcessingException::class)
    private fun getGlTextureProcessorsForGlEffects(
        context: Context,
        effects: List<Effect>,
        eglDisplay: EGLDisplay,
        eglContext: EGLContext,
        listener: FrameProcessor.Listener,
        debugViewProvider: DebugViewProvider,
        colorInfo: ColorInfo,
        releaseFramesAutomatically: Boolean
    ): ImmutableList<GlTextureProcessor> {
      val textureProcessorListBuilder = ImmutableList.Builder<GlTextureProcessor>()
      var matrixTransformationListBuilder = ImmutableList.Builder<GlMatrixTransformation>()
      var rgbMatrixListBuilder = ImmutableList.Builder<RgbMatrix>()
      var sampleFromExternalTexture = true

      for (i in 0 until effects.size) {
        val effect = effects[i]
        checkArgument(effect is GlEffect, "GlEffectsFrameProcessor only supports GlEffects")
        val glEffect = effect as GlEffect
        if (glEffect is GlMatrixTransformation) {
          matrixTransformationListBuilder.add(glEffect)
          continue
        }
        if (glEffect is RgbMatrix) {
          rgbMatrixListBuilder.add(glEffect)
          continue
        }
        val matrixTransformations = matrixTransformationListBuilder.build()
        val rgbMatrices = rgbMatrixListBuilder.build()
        if (matrixTransformations.isNotEmpty() || rgbMatrices.isNotEmpty() || sampleFromExternalTexture) {
          val matrixTextureProcessor: MatrixTextureProcessor =
              if (sampleFromExternalTexture) {
                MatrixTextureProcessor.createWithExternalSamplerApplyingEotf(
                    context, matrixTransformations, rgbMatrices, colorInfo)
              } else {
                MatrixTextureProcessor.create(
                    context, matrixTransformations, rgbMatrices, ColorInfo.isTransferHdr(colorInfo))
              }
          textureProcessorListBuilder.add(matrixTextureProcessor)
          matrixTransformationListBuilder = ImmutableList.Builder()
          rgbMatrixListBuilder = ImmutableList.Builder()
          sampleFromExternalTexture = false
        }
        val proc = checkNotNull(glEffect.toGlTextureProcessor(context, ColorInfo.isTransferHdr(colorInfo)))
        textureProcessorListBuilder.add(proc)
      }

      textureProcessorListBuilder.add(
          FinalMatrixTextureProcessorWrapper(
              context,
              eglDisplay,
              eglContext,
              matrixTransformationListBuilder.build(),
              rgbMatrixListBuilder.build(),
              listener,
              debugViewProvider,
              sampleFromExternalTexture,
              colorInfo,
              releaseFramesAutomatically))
      return textureProcessorListBuilder.build()
    }

    private fun chainTextureProcessorsWithListeners(
        textureProcessors: ImmutableList<GlTextureProcessor>,
        frameProcessingTaskExecutor: FrameProcessingTaskExecutor,
        frameProcessorListener: FrameProcessor.Listener
    ) {
      for (i in 0 until textureProcessors.size - 1) {
        val producingGlTextureProcessor = textureProcessors[i]
        val consumingGlTextureProcessor = textureProcessors[i + 1]
        val chainingGlTextureProcessorListener =
            ChainingGlTextureProcessorListener(
                producingGlTextureProcessor,
                consumingGlTextureProcessor,
                frameProcessingTaskExecutor)
        producingGlTextureProcessor.setOutputListener(chainingGlTextureProcessorListener)
        producingGlTextureProcessor.setErrorListener { e -> frameProcessorListener.onFrameProcessingError(e) }
        consumingGlTextureProcessor.setInputListener(chainingGlTextureProcessorListener)
      }
    }
  }
}
