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
package com.google.android.exoplayer2.upstream

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.TraceUtil
import com.google.android.exoplayer2.util.Util
import java.io.IOException
import java.util.concurrent.ExecutorService
import kotlin.math.min

/** Manages the background loading of [Loadable]s. */
class Loader(threadNameSuffix: String) : LoaderErrorThrower {

    /** Thrown when an unexpected exception or error is encountered during loading. */
    class UnexpectedLoaderException(cause: Throwable) :
        IOException("Unexpected " + cause.javaClass.simpleName + ": " + cause.message, cause)

    /** An object that can be loaded using a [Loader]. */
    interface Loadable {
        /**
         * Cancels the load.
         */
        fun cancelLoad()

        /**
         * Performs the load, returning on completion or cancellation.
         *
         * @throws IOException If the input could not be loaded.
         */
        @Throws(IOException::class)
        fun load()
    }

    /** A callback to be notified of [Loader] events. */
    interface Callback<T : Loadable> {
        /**
         * Called when a load has completed.
         *
         * @param loadable The loadable whose load has completed.
         * @param elapsedRealtimeMs [SystemClock.elapsedRealtime] when the load ended.
         * @param loadDurationMs The duration in milliseconds of the load since [startLoading]
         *     was called.
         */
        fun onLoadCompleted(loadable: T, elapsedRealtimeMs: Long, loadDurationMs: Long)

        /**
         * Called when a load has been canceled.
         *
         * @param loadable The loadable whose load has been canceled.
         * @param elapsedRealtimeMs [SystemClock.elapsedRealtime] when the load was canceled.
         * @param loadDurationMs The duration in milliseconds of the load since [startLoading]
         *     was called up to the point at which it was canceled.
         * @param released True if the load was canceled because the [Loader] was released. False
         *     otherwise.
         */
        fun onLoadCanceled(loadable: T, elapsedRealtimeMs: Long, loadDurationMs: Long, released: Boolean)

        /**
         * Called when a load encounters an error.
         *
         * @param loadable The loadable whose load has encountered an error.
         * @param elapsedRealtimeMs [SystemClock.elapsedRealtime] when the error occurred.
         * @param loadDurationMs The duration in milliseconds of the load since [startLoading]
         *     was called up to the point at which the error occurred.
         * @param error The load error.
         * @param errorCount The number of errors this load has encountered, including this one.
         * @return The desired error handling action. One of [RETRY], [RETRY_RESET_ERROR_COUNT], [DONT_RETRY],
         *     [DONT_RETRY_FATAL] or a retry action created by [createRetryAction].
         */
        fun onLoadError(
            loadable: T,
            elapsedRealtimeMs: Long,
            loadDurationMs: Long,
            error: IOException,
            errorCount: Int
        ): LoadErrorAction
    }

    /** A callback to be notified when a [Loader] has finished being released. */
    fun interface ReleaseCallback {
        /** Called when the [Loader] has finished being released. */
        fun onLoaderReleased()
    }

    /**
     * Action that can be taken in response to [Callback.onLoadError].
     */
    class LoadErrorAction internal constructor(
        val type: Int,
        val retryDelayMillis: Long
    ) {
        /** Returns whether this is a retry action. */
        fun isRetry(): Boolean {
            return type == ACTION_TYPE_RETRY || type == ACTION_TYPE_RETRY_AND_RESET_ERROR_COUNT
        }
    }

    private val downloadExecutorService: ExecutorService =
        Util.newSingleThreadExecutor(THREAD_NAME_PREFIX + threadNameSuffix)

    private var currentTask: LoadTask<out Loadable>? = null
    private var fatalError: IOException? = null

    /**
     * Whether the last call to [startLoading] resulted in a fatal error. Calling [maybeThrowError]
     * will throw the fatal error.
     */
    fun hasFatalError(): Boolean {
        return fatalError != null
    }

    /** Clears any stored fatal error. */
    fun clearFatalError() {
        fatalError = null
    }

    /**
     * Starts loading a [Loadable].
     *
     * The calling thread must be a [Looper] thread, which is the thread on which the [Callback]
     * will be called.
     *
     * @param T The type of the loadable.
     * @param loadable The [Loadable] to load.
     * @param callback A callback to be called when the load ends.
     * @param defaultMinRetryCount The minimum number of times the load must be retried before
     *     [maybeThrowError] will propagate an error.
     * @return [SystemClock.elapsedRealtime] when the load started.
     */
    fun <T : Loadable> startLoading(
        loadable: T,
        callback: Callback<T>,
        defaultMinRetryCount: Int
    ): Long {
        val looper = Assertions.checkStateNotNull(Looper.myLooper())!!
        fatalError = null
        val startTimeMs = SystemClock.elapsedRealtime()
        LoadTask(looper, loadable, callback, defaultMinRetryCount, startTimeMs).start(0)
        return startTimeMs
    }

    /** Returns whether the loader is currently loading. */
    fun isLoading(): Boolean {
        return currentTask != null
    }

    /**
     * Cancels the current load.
     */
    fun cancelLoading() {
        Assertions.checkStateNotNull(currentTask)!!.cancel(false)
    }

    /** Releases the loader. This method should be called when the loader is no longer required. */
    fun release() {
        release(null)
    }

    /**
     * Releases the loader. This method should be called when the loader is no longer required.
     *
     * @param callback An optional callback to be called on the loading thread once the loader has
     *     been released.
     */
    fun release(callback: ReleaseCallback?) {
        currentTask?.cancel(true)
        if (callback != null) {
            downloadExecutorService.execute(ReleaseTask(callback))
        }
        downloadExecutorService.shutdown()
    }

    @Throws(IOException::class)
    override fun maybeThrowError() {
        maybeThrowError(Int.MIN_VALUE)
    }

    @Throws(IOException::class)
    override fun maybeThrowError(minRetryCount: Int) {
        if (fatalError != null) {
            throw fatalError!!
        } else if (currentTask != null) {
            currentTask!!.maybeThrowError(
                if (minRetryCount == Int.MIN_VALUE) currentTask!!.defaultMinRetryCount else minRetryCount
            )
        }
    }

    @SuppressLint("HandlerLeak")
    private inner class LoadTask<T : Loadable>(
        looper: Looper,
        private val loadable: T,
        private var callback: Loader.Callback<T>?,
        val defaultMinRetryCount: Int,
        private val startTimeMs: Long
    ) : Handler(looper), Runnable {

        private var currentError: IOException? = null
        private var errorCount: Int = 0

        private var executorThread: Thread? = null
        private var canceled: Boolean = false
        @Volatile private var released: Boolean = false

        @Throws(IOException::class)
        fun maybeThrowError(minRetryCount: Int) {
            if (currentError != null && errorCount > minRetryCount) {
                throw currentError!!
            }
        }

        fun start(delayMillis: Long) {
            Assertions.checkState(currentTask == null)
            currentTask = this
            if (delayMillis > 0) {
                sendEmptyMessageDelayed(MSG_START, delayMillis)
            } else {
                execute()
            }
        }

        fun cancel(released: Boolean) {
            this.released = released
            currentError = null
            if (hasMessages(MSG_START)) {
                // The task has not been given to the executor yet.
                canceled = true
                removeMessages(MSG_START)
                if (!released) {
                    sendEmptyMessage(MSG_FINISH)
                }
            } else {
                // The task has been given to the executor.
                synchronized(this) {
                    canceled = true
                    loadable.cancelLoad()
                    executorThread?.interrupt()
                }
            }
            if (released) {
                finish()
                val nowMs = SystemClock.elapsedRealtime()
                val cb = Assertions.checkNotNull(callback)
                cb!!.onLoadCanceled(loadable, nowMs, nowMs - startTimeMs, true)
                callback = null
            }
        }

        override fun run() {
            try {
                val shouldLoad: Boolean
                synchronized(this) {
                    shouldLoad = !canceled
                    executorThread = Thread.currentThread()
                }
                if (shouldLoad) {
                    TraceUtil.beginSection("load:" + loadable.javaClass.simpleName)
                    try {
                        loadable.load()
                    } finally {
                        TraceUtil.endSection()
                    }
                }
                synchronized(this) {
                    executorThread = null
                    // Clear the interrupted flag if set, to avoid it leaking into a subsequent task.
                    Thread.interrupted()
                }
                if (!released) {
                    sendEmptyMessage(MSG_FINISH)
                }
            } catch (e: IOException) {
                if (!released) {
                    obtainMessage(MSG_IO_EXCEPTION, e).sendToTarget()
                }
            } catch (e: Exception) {
                // This should never happen, but handle it anyway.
                if (!released) {
                    Log.e(TAG, "Unexpected exception loading stream", e)
                    obtainMessage(MSG_IO_EXCEPTION, UnexpectedLoaderException(e)).sendToTarget()
                }
            } catch (e: OutOfMemoryError) {
                if (!released) {
                    Log.e(TAG, "OutOfMemory error loading stream", e)
                    obtainMessage(MSG_IO_EXCEPTION, UnexpectedLoaderException(e)).sendToTarget()
                }
            } catch (e: Error) {
                if (!released) {
                    Log.e(TAG, "Unexpected error loading stream", e)
                    obtainMessage(MSG_FATAL_ERROR, e).sendToTarget()
                }
                throw e
            }
        }

        override fun handleMessage(msg: Message) {
            if (released) {
                return
            }
            if (msg.what == MSG_START) {
                execute()
                return
            }
            if (msg.what == MSG_FATAL_ERROR) {
                throw msg.obj as Error
            }
            finish()
            val nowMs = SystemClock.elapsedRealtime()
            val durationMs = nowMs - startTimeMs
            val cb = Assertions.checkNotNull(this.callback)!!
            if (canceled) {
                cb.onLoadCanceled(loadable, nowMs, durationMs, false)
                return
            }
            when (msg.what) {
                MSG_FINISH -> {
                    try {
                        cb.onLoadCompleted(loadable, nowMs, durationMs)
                    } catch (e: RuntimeException) {
                        Log.e(TAG, "Unexpected exception handling load completed", e)
                        fatalError = UnexpectedLoaderException(e)
                    }
                }
                MSG_IO_EXCEPTION -> {
                    val error = msg.obj as IOException
                    currentError = error
                    errorCount++
                    val action = cb.onLoadError(loadable, nowMs, durationMs, error, errorCount)
                    if (action.type == ACTION_TYPE_DONT_RETRY_FATAL) {
                        fatalError = currentError
                    } else if (action.type != ACTION_TYPE_DONT_RETRY) {
                        if (action.type == ACTION_TYPE_RETRY_AND_RESET_ERROR_COUNT) {
                            errorCount = 1
                        }
                        start(
                            if (action.retryDelayMillis != C.TIME_UNSET) action.retryDelayMillis else getRetryDelayMillis()
                        )
                    }
                }
            }
        }

        private fun execute() {
            currentError = null
            downloadExecutorService.execute(Assertions.checkNotNull(currentTask)!!)
        }

        private fun finish() {
            currentTask = null
        }

        private fun getRetryDelayMillis(): Long {
            return min((errorCount - 1) * 1000, 5000).toLong()
        }
    }

    private class ReleaseTask(private val callback: ReleaseCallback) : Runnable {
        override fun run() {
            callback.onLoaderReleased()
        }
    }

    companion object {
        private const val THREAD_NAME_PREFIX = "ExoPlayer:Loader:"

        private const val ACTION_TYPE_RETRY = 0
        private const val ACTION_TYPE_RETRY_AND_RESET_ERROR_COUNT = 1
        private const val ACTION_TYPE_DONT_RETRY = 2
        private const val ACTION_TYPE_DONT_RETRY_FATAL = 3

        private const val TAG = "LoadTask"

        private const val MSG_START = 0
        private const val MSG_FINISH = 1
        private const val MSG_IO_EXCEPTION = 2
        private const val MSG_FATAL_ERROR = 3

        /** Retries the load using the default delay. */
        @JvmField
        val RETRY: LoadErrorAction = createRetryAction(/* resetErrorCount= */ false, C.TIME_UNSET)

        /** Retries the load using the default delay and resets the error count. */
        @JvmField
        val RETRY_RESET_ERROR_COUNT: LoadErrorAction = createRetryAction(/* resetErrorCount= */ true, C.TIME_UNSET)

        /** Discards the failed [Loadable] and ignores any errors that have occurred. */
        @JvmField
        val DONT_RETRY: LoadErrorAction = LoadErrorAction(ACTION_TYPE_DONT_RETRY, C.TIME_UNSET)

        /**
         * Discards the failed [Loadable]. The next call to [maybeThrowError] will throw
         * the last load error.
         */
        @JvmField
        val DONT_RETRY_FATAL: LoadErrorAction = LoadErrorAction(ACTION_TYPE_DONT_RETRY_FATAL, C.TIME_UNSET)

        /**
         * Creates a [LoadErrorAction] for retrying with the given parameters.
         *
         * @param resetErrorCount Whether the previous error count should be set to zero.
         * @param retryDelayMillis The number of milliseconds to wait before retrying.
         * @return A [LoadErrorAction] for retrying with the given parameters.
         */
        @JvmStatic
        fun createRetryAction(resetErrorCount: Boolean, retryDelayMillis: Long): LoadErrorAction {
            return LoadErrorAction(
                if (resetErrorCount) ACTION_TYPE_RETRY_AND_RESET_ERROR_COUNT else ACTION_TYPE_RETRY,
                retryDelayMillis
            )
        }
    }
}
