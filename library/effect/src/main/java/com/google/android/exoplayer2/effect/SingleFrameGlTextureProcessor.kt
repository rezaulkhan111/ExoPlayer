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

import android.util.Pair
import androidx.annotation.CallSuper
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.FrameProcessingException
import com.google.android.exoplayer2.util.GlUtil

/**
 * Manages a GLSL shader program for processing a frame. Implementations generally copy input pixels
 * into an output frame, with changes to pixels specific to the implementation.
 */
abstract class SingleFrameGlTextureProcessor(private val useHdr: Boolean) : GlTextureProcessor {

  private var inputListener: GlTextureProcessor.InputListener = object : GlTextureProcessor.InputListener {}
  private var outputListener: GlTextureProcessor.OutputListener = object : GlTextureProcessor.OutputListener {}
  private var errorListener: GlTextureProcessor.ErrorListener = GlTextureProcessor.ErrorListener { }
  private var inputWidth = 0
  private var inputHeight = 0
  private var outputTexture: TextureInfo? = null
  private var outputTextureInUse = false

  /**
   * Configures the texture processor based on the input dimensions.
   */
  abstract fun configure(inputWidth: Int, inputHeight: Int): Pair<Int, Int>

  /**
   * Draws one frame.
   */
  @Throws(FrameProcessingException::class)
  abstract fun drawFrame(inputTexId: Int, presentationTimeUs: Long)

  override fun setInputListener(inputListener: GlTextureProcessor.InputListener?) {
    this.inputListener = inputListener ?: object : GlTextureProcessor.InputListener {}
    if (!outputTextureInUse) {
      this.inputListener.onReadyToAcceptInputFrame()
    }
  }

  override fun setOutputListener(outputListener: GlTextureProcessor.OutputListener?) {
    this.outputListener = outputListener ?: object : GlTextureProcessor.OutputListener {}
  }

  override fun setErrorListener(errorListener: GlTextureProcessor.ErrorListener?) {
    this.errorListener = errorListener ?: GlTextureProcessor.ErrorListener { }
  }

  override fun queueInputFrame(inputTexture: TextureInfo?, presentationTimeUs: Long) {
    checkState(
        !outputTextureInUse,
        "The texture processor does not currently accept input frames. Release prior output frames first.")

    val inputTex = checkNotNull(inputTexture)
    try {
      if (outputTexture == null ||
          inputTex.width != inputWidth ||
          inputTex.height != inputHeight) {
        configureOutputTexture(inputTex.width, inputTex.height)
      }
      outputTextureInUse = true
      val outTex = outputTexture!!
      GlUtil.focusFramebufferUsingCurrentContext(
          outTex.fboId, outTex.width, outTex.height)
      GlUtil.clearOutputFrame()
      drawFrame(inputTex.texId, presentationTimeUs)
      inputListener.onInputFrameProcessed(inputTex)
      outputListener.onOutputFrameAvailable(outTex, presentationTimeUs)
    } catch (e: Exception) {
      errorListener.onFrameProcessingError(
          if (e is FrameProcessingException) e else FrameProcessingException(e))
    }
  }

  @Throws(GlUtil.GlException::class)
  private fun configureOutputTexture(inputWidth: Int, inputHeight: Int) {
    this.inputWidth = inputWidth
    this.inputHeight = inputHeight
    val outputSize = configure(inputWidth, inputHeight)
    val outTex = outputTexture
    if (outTex == null ||
        outputSize.first != outTex.width ||
        outputSize.second != outTex.height) {
      if (outTex != null) {
        GlUtil.deleteTexture(outTex.texId)
      }
      val outputTexId = GlUtil.createTexture(outputSize.first, outputSize.second, useHdr)
      val outputFboId = GlUtil.createFboForTexture(outputTexId)
      outputTexture = TextureInfo(outputTexId, outputFboId, outputSize.first, outputSize.second)
    }
  }

  override fun releaseOutputFrame(outputTexture: TextureInfo?) {
    outputTextureInUse = false
    inputListener.onReadyToAcceptInputFrame()
  }

  override fun signalEndOfCurrentInputStream() {
    outputListener.onCurrentOutputStreamEnded()
  }

  @CallSuper
  @Throws(FrameProcessingException::class)
  override fun release() {
    val outTex = outputTexture
    if (outTex != null) {
      try {
        GlUtil.deleteTexture(outTex.texId)
      } catch (e: GlUtil.GlException) {
        throw FrameProcessingException(e)
      }
    }
  }
}
