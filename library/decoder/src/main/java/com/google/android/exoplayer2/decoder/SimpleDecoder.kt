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
package com.google.android.exoplayer2.decoder

import androidx.annotation.CallSuper
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkState
import java.util.ArrayDeque

/**
 * Base class for [Decoder]s that use their own decode thread and decode each input buffer
 * immediately into a corresponding output buffer.
 */
abstract class SimpleDecoder<I : DecoderInputBuffer, O : DecoderOutputBuffer, E : DecoderException> protected constructor(
    private val availableInputBuffers: Array<I>,
    private val availableOutputBuffers: Array<O>
) : Decoder<I, O, E> {

  private val decodeThread: Thread

  private val lock = Any()
  private val queuedInputBuffers: ArrayDeque<I> = ArrayDeque()
  private val queuedOutputBuffers: ArrayDeque<O> = ArrayDeque()

  private var availableInputBufferCount: Int = availableInputBuffers.size
  private var availableOutputBufferCount: Int = availableOutputBuffers.size
  private var dequeuedInputBuffer: I? = null

  private var exception: E? = null
  private var flushed = false
  private var released = false
  private var skippedOutputBufferCount = 0

  init {
    for (i in 0 until availableInputBufferCount) {
      availableInputBuffers[i] = createInputBuffer()
    }
    for (i in 0 until availableOutputBufferCount) {
      availableOutputBuffers[i] = createOutputBuffer()
    }
    decodeThread = object : Thread("ExoPlayer:SimpleDecoder") {
      override fun run() {
        this@SimpleDecoder.decodeLoop()
      }
    }
    decodeThread.start()
  }

  /** Sets the initial size of each input buffer. */
  protected fun setInitialInputBufferSize(size: Int) {
    checkState(availableInputBufferCount == availableInputBuffers.size)
    for (inputBuffer in availableInputBuffers) {
      inputBuffer.ensureSpaceForWrite(size)
    }
  }

  @Throws(DecoderException::class)
  override fun dequeueInputBuffer(): I? {
    synchronized(lock) {
      maybeThrowException()
      checkState(dequeuedInputBuffer == null)
      dequeuedInputBuffer =
          if (availableInputBufferCount == 0) null else availableInputBuffers[--availableInputBufferCount]
      return dequeuedInputBuffer
    }
  }

  @Throws(DecoderException::class)
  override fun queueInputBuffer(inputBuffer: I) {
    synchronized(lock) {
      maybeThrowException()
      checkArgument(inputBuffer === dequeuedInputBuffer)
      queuedInputBuffers.addLast(inputBuffer)
      maybeNotifyDecodeLoop()
      dequeuedInputBuffer = null
    }
  }

  @Throws(DecoderException::class)
  override fun dequeueOutputBuffer(): O? {
    synchronized(lock) {
      maybeThrowException()
      if (queuedOutputBuffers.isEmpty()) {
        return null
      }
      return queuedOutputBuffers.removeFirst()
    }
  }

  /** Releases an output buffer back to the decoder. */
  @CallSuper
  protected open fun releaseOutputBuffer(outputBuffer: O) {
    synchronized(lock) {
      releaseOutputBufferInternal(outputBuffer)
      maybeNotifyDecodeLoop()
    }
  }

  override fun flush() {
    synchronized(lock) {
      flushed = true
      skippedOutputBufferCount = 0
      val dequeued = dequeuedInputBuffer
      if (dequeued != null) {
        releaseInputBufferInternal(dequeued)
        dequeuedInputBuffer = null
      }
      while (!queuedInputBuffers.isEmpty()) {
        releaseInputBufferInternal(queuedInputBuffers.removeFirst())
      }
      while (!queuedOutputBuffers.isEmpty()) {
        queuedOutputBuffers.removeFirst().release()
      }
    }
  }

  @CallSuper
  override fun release() {
    synchronized(lock) {
      released = true
      (lock as java.lang.Object).notify()
    }
    try {
      decodeThread.join()
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
    }
  }

  @Throws(DecoderException::class)
  private fun maybeThrowException() {
    val exc = exception
    if (exc != null) {
      throw exc
    }
  }

  private fun maybeNotifyDecodeLoop() {
    if (canDecodeBuffer()) {
      (lock as java.lang.Object).notify()
    }
  }

  private fun decodeLoop() {
    try {
      while (decode()) {
        // Do nothing.
      }
    } catch (e: InterruptedException) {
      throw IllegalStateException(e)
    }
  }

  @Throws(InterruptedException::class)
  private fun decode(): Boolean {
    val inputBuffer: I
    val outputBuffer: O
    val resetDecoder: Boolean

    synchronized(lock) {
      while (!released && !canDecodeBuffer()) {
        (lock as java.lang.Object).wait()
      }
      if (released) {
        return false
      }
      inputBuffer = queuedInputBuffers.removeFirst()
      outputBuffer = availableOutputBuffers[--availableOutputBufferCount]
      resetDecoder = flushed
      flushed = false
    }

    if (inputBuffer.isEndOfStream()) {
      outputBuffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
    } else {
      if (inputBuffer.isDecodeOnly()) {
        outputBuffer.addFlag(C.BUFFER_FLAG_DECODE_ONLY)
      }
      if (inputBuffer.isFirstSample()) {
        outputBuffer.addFlag(C.BUFFER_FLAG_FIRST_SAMPLE)
      }
      var exc: E? = null
      try {
        exc = decode(inputBuffer, outputBuffer, resetDecoder)
      } catch (e: RuntimeException) {
        exc = createUnexpectedDecodeException(e)
      } catch (e: OutOfMemoryError) {
        exc = createUnexpectedDecodeException(e)
      }
      if (exc != null) {
        synchronized(lock) {
          exception = exc
        }
        return false
      }
    }

    synchronized(lock) {
      if (flushed) {
        outputBuffer.release()
      } else if (outputBuffer.isDecodeOnly()) {
        skippedOutputBufferCount++
        outputBuffer.release()
      } else {
        outputBuffer.skippedOutputBufferCount = skippedOutputBufferCount
        skippedOutputBufferCount = 0
        queuedOutputBuffers.addLast(outputBuffer)
      }
      releaseInputBufferInternal(inputBuffer)
    }

    return true
  }

  private fun canDecodeBuffer(): Boolean {
    return !queuedInputBuffers.isEmpty() && availableOutputBufferCount > 0
  }

  private fun releaseInputBufferInternal(inputBuffer: I) {
    inputBuffer.clear()
    availableInputBuffers[availableInputBufferCount++] = inputBuffer
  }

  private fun releaseOutputBufferInternal(outputBuffer: O) {
    outputBuffer.clear()
    availableOutputBuffers[availableOutputBufferCount++] = outputBuffer
  }

  protected abstract fun createInputBuffer(): I

  protected abstract fun createOutputBuffer(): O

  protected abstract fun createUnexpectedDecodeException(error: Throwable): E

  protected abstract fun decode(inputBuffer: I, outputBuffer: O, reset: Boolean): E?
}
