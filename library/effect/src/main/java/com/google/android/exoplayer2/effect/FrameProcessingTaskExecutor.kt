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

import com.google.android.exoplayer2.util.FrameProcessingException
import com.google.android.exoplayer2.util.FrameProcessor
import com.google.android.exoplayer2.util.GlUtil
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wrapper around a single thread [ExecutorService] for executing [FrameProcessingTask] instances.
 */
internal class FrameProcessingTaskExecutor(
    private val singleThreadExecutorService: ExecutorService,
    private val listener: FrameProcessor.Listener
) {

  private val futures: ConcurrentLinkedQueue<Future<*>> = ConcurrentLinkedQueue()
  private val highPriorityTasks: ConcurrentLinkedQueue<FrameProcessingTask> = ConcurrentLinkedQueue()
  private val shouldCancelTasks: AtomicBoolean = AtomicBoolean()

  /**
   * Submits the given [FrameProcessingTask] to be executed after all pending tasks have completed.
   */
  fun submit(task: FrameProcessingTask) {
    if (shouldCancelTasks.get()) {
      return
    }
    try {
      futures.add(wrapTaskAndSubmitToExecutorService(task))
    } catch (e: RejectedExecutionException) {
      handleException(e)
    }
  }

  /**
   * Submits the given [FrameProcessingTask] to be executed after the currently running task
   * and all previously submitted high-priority tasks have completed.
   */
  fun submitWithHighPriority(task: FrameProcessingTask) {
    if (shouldCancelTasks.get()) {
      return
    }
    highPriorityTasks.add(task)
    submit { }
  }

  /**
   * Cancels remaining tasks, runs the given release task, and shuts down the background thread.
   */
  @Throws(InterruptedException::class)
  fun release(releaseTask: FrameProcessingTask, releaseWaitTimeMs: Long) {
    shouldCancelTasks.set(true)
    cancelNonStartedTasks()
    val releaseFuture = wrapTaskAndSubmitToExecutorService(releaseTask)
    singleThreadExecutorService.shutdown()
    try {
      if (!singleThreadExecutorService.awaitTermination(releaseWaitTimeMs, TimeUnit.MILLISECONDS)) {
        listener.onFrameProcessingError(FrameProcessingException("Release timed out"))
      }
      releaseFuture.get()
    } catch (e: ExecutionException) {
      listener.onFrameProcessingError(FrameProcessingException(e))
    }
  }

  private fun wrapTaskAndSubmitToExecutorService(defaultPriorityTask: FrameProcessingTask): Future<*> {
    return singleThreadExecutorService.submit {
      try {
        while (!highPriorityTasks.isEmpty()) {
          highPriorityTasks.remove().run()
        }
        defaultPriorityTask.run()
        removeFinishedFutures()
      } catch (e: Exception) {
        if (e is FrameProcessingException || e is GlUtil.GlException || e is RuntimeException) {
          handleException(e)
        } else {
          throw e
        }
      }
    }
  }

  private fun cancelNonStartedTasks() {
    while (!futures.isEmpty()) {
      futures.remove().cancel(false)
    }
  }

  private fun handleException(exception: Exception) {
    if (shouldCancelTasks.getAndSet(true)) {
      return
    }
    listener.onFrameProcessingError(FrameProcessingException.from(exception))
    cancelNonStartedTasks()
  }

  private fun removeFinishedFutures() {
    while (!futures.isEmpty()) {
      if (!futures.element().isDone) {
        return
      }
      try {
        futures.remove().get()
      } catch (impossible: ExecutionException) {
        handleException(IllegalStateException("Unexpected error", impossible))
      } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        handleException(e)
      }
    }
  }
}
