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
import androidx.annotation.GuardedBy
import com.google.android.exoplayer2.C
import java.util.ArrayDeque
import java.util.Queue

/**
 * Connects a producing and a consuming [GlTextureProcessor] instance.
 *
 * <p>This listener should be set as [GlTextureProcessor.InputListener] on the consuming [GlTextureProcessor] and as [GlTextureProcessor.OutputListener] on the producing [GlTextureProcessor].
 */
internal class ChainingGlTextureProcessorListener(
    private val producingGlTextureProcessor: GlTextureProcessor,
    private val consumingGlTextureProcessor: GlTextureProcessor,
    private val frameProcessingTaskExecutor: FrameProcessingTaskExecutor
) : GlTextureProcessor.InputListener, GlTextureProcessor.OutputListener {

  @GuardedBy("this")
  private val availableFrames: Queue<Pair<TextureInfo, Long>> = ArrayDeque()

  @GuardedBy("this")
  private var consumingGlTextureProcessorInputCapacity = 0

  @Synchronized
  override fun onReadyToAcceptInputFrame() {
    val pendingFrame = availableFrames.poll()
    if (pendingFrame == null) {
      consumingGlTextureProcessorInputCapacity++
      return
    }

    val presentationTimeUs = pendingFrame.second
    if (presentationTimeUs == C.TIME_END_OF_SOURCE) {
      frameProcessingTaskExecutor.submit {
        consumingGlTextureProcessor.signalEndOfCurrentInputStream()
      }
    } else {
      val textureInfo = pendingFrame.first
      frameProcessingTaskExecutor.submit {
        consumingGlTextureProcessor.queueInputFrame(
            /* inputTexture= */ textureInfo, presentationTimeUs)
      }
    }
  }

  override fun onInputFrameProcessed(inputTexture: TextureInfo?) {
    frameProcessingTaskExecutor.submit {
      producingGlTextureProcessor.releaseOutputFrame(inputTexture)
    }
  }

  @Synchronized
  override fun onOutputFrameAvailable(
      outputTexture: TextureInfo?,
      presentationTimeUs: Long
  ) {
    if (consumingGlTextureProcessorInputCapacity > 0) {
      frameProcessingTaskExecutor.submit {
        consumingGlTextureProcessor.queueInputFrame(
            /* inputTexture= */ outputTexture, presentationTimeUs)
      }
      consumingGlTextureProcessorInputCapacity--
    } else {
      availableFrames.add(Pair(outputTexture, presentationTimeUs))
    }
  }

  @Synchronized
  override fun onCurrentOutputStreamEnded() {
    if (!availableFrames.isEmpty()) {
      availableFrames.add(Pair(TextureInfo.UNSET, C.TIME_END_OF_SOURCE))
    } else {
      frameProcessingTaskExecutor.submit {
        consumingGlTextureProcessor.signalEndOfCurrentInputStream()
      }
    }
  }
}
