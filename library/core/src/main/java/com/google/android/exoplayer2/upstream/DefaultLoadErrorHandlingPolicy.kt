/*
 * Copyright (C) 2018 The Android Open Source Project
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

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ParserException
import com.google.android.exoplayer2.upstream.HttpDataSource.CleartextNotPermittedException
import com.google.android.exoplayer2.upstream.HttpDataSource.InvalidResponseCodeException
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy.FallbackOptions
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy.FallbackSelection
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import com.google.android.exoplayer2.upstream.Loader.UnexpectedLoaderException
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.math.min

/** Default implementation of [LoadErrorHandlingPolicy]. */
open class DefaultLoadErrorHandlingPolicy @JvmOverloads constructor(
    private val minimumLoadableRetryCount: Int = DEFAULT_BEHAVIOR_MIN_LOADABLE_RETRY_COUNT,
) : LoadErrorHandlingPolicy {

    /**
     * Returns whether a loader should fall back to using another resource on encountering an error,
     * and if so the duration for which the failing resource should be excluded.
     *
     * <ul>
     *   <li>This policy will only specify a fallback if [isEligibleForFallback] returns `true`
     *       for the error.
     *   <li>This policy will always specify a location fallback rather than a track fallback if both
     *       [FallbackOptions.isFallbackAvailable] are available.
     *   <li>When a fallback is specified, the duration for which the failing resource will be
     *       excluded is [DEFAULT_LOCATION_EXCLUSION_MS] or [DEFAULT_TRACK_EXCLUSION_MS],
     *       depending on the fallback type.
     * </ul>
     */
    override fun getFallbackSelectionFor(
        fallbackOptions: FallbackOptions?,
        loadErrorInfo: LoadErrorInfo?,
    ): FallbackSelection? {
        if (loadErrorInfo == null || fallbackOptions == null || (!isEligibleForFallback(loadErrorInfo.exception))) {
            return null
        }
        // Prefer location fallbacks to track fallbacks, when both are available.
        if (fallbackOptions.isFallbackAvailable(LoadErrorHandlingPolicy.FALLBACK_TYPE_LOCATION)) {
            return FallbackSelection(
                LoadErrorHandlingPolicy.FALLBACK_TYPE_LOCATION,
                DEFAULT_LOCATION_EXCLUSION_MS,
            )
        } else if (fallbackOptions.isFallbackAvailable(LoadErrorHandlingPolicy.FALLBACK_TYPE_TRACK)) {
            return FallbackSelection(
                LoadErrorHandlingPolicy.FALLBACK_TYPE_TRACK,
                DEFAULT_TRACK_EXCLUSION_MS,
            )
        }
        return null
    }

    /**
     * Retries for any exception that is not a subclass of [ParserException], [FileNotFoundException],
     * [CleartextNotPermittedException] or [UnexpectedLoaderException], and for which
     * [DataSourceException.isCausedByPositionOutOfRange] returns `false`. The retry delay is
     * calculated as `Math.min((errorCount - 1) * 1000, 5000)`.
     */
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorInfo?): Long {
        if (loadErrorInfo == null) {
            return C.TIME_UNSET
        }
        val exception = loadErrorInfo.exception
        return if (exception is ParserException ||
            exception is FileNotFoundException ||
            exception is CleartextNotPermittedException ||
            exception is UnexpectedLoaderException ||
            DataSourceException.isCausedByPositionOutOfRange(exception)
        ) {
            C.TIME_UNSET
        } else {
            min((loadErrorInfo.errorCount - 1) * 1000, 5000).toLong()
        }
    }

    /**
     * See [DefaultLoadErrorHandlingPolicy] for documentation about the behavior of this method.
     */
    override fun getMinimumLoadableRetryCount(dataType: Int): Int {
        return if (minimumLoadableRetryCount == DEFAULT_BEHAVIOR_MIN_LOADABLE_RETRY_COUNT) {
            if (dataType == C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE) {
                DEFAULT_MIN_LOADABLE_RETRY_COUNT_PROGRESSIVE_LIVE
            } else {
                DEFAULT_MIN_LOADABLE_RETRY_COUNT
            }
        } else {
            minimumLoadableRetryCount
        }
    }

    /** Returns whether an error should trigger a fallback if possible. */
    protected open fun isEligibleForFallback(exception: IOException): Boolean {
        if (exception !is InvalidResponseCodeException) {
            return false
        }
        val responseCode = exception.responseCode
        return responseCode == 403 || // HTTP 403 Forbidden.
            responseCode == 404 || // HTTP 404 Not Found.
            responseCode == 410 || // HTTP 410 Gone.
            responseCode == 416 || // HTTP 416 Range Not Satisfiable.
            responseCode == 500 || // HTTP 500 Internal Server Error.
            responseCode == 503 // HTTP 503 Service Unavailable.
    }

    companion object {
        /** The default minimum number of times to retry loading data prior to propagating the error. */
        const val DEFAULT_MIN_LOADABLE_RETRY_COUNT = 3

        /**
         * The default minimum number of times to retry loading prior to failing for progressive live
         * streams.
         */
        const val DEFAULT_MIN_LOADABLE_RETRY_COUNT_PROGRESSIVE_LIVE = 6

        /** The default duration for which a track is excluded in milliseconds. */
        const val DEFAULT_TRACK_EXCLUSION_MS = 60_000L

        /**
         * @deprecated Use [DEFAULT_TRACK_EXCLUSION_MS] instead.
         */
        @Deprecated("Use DEFAULT_TRACK_EXCLUSION_MS instead.")
        const val DEFAULT_TRACK_BLACKLIST_MS = DEFAULT_TRACK_EXCLUSION_MS

        /** The default duration for which a location is excluded in milliseconds. */
        const val DEFAULT_LOCATION_EXCLUSION_MS = 5 * 60_000L

        private const val DEFAULT_BEHAVIOR_MIN_LOADABLE_RETRY_COUNT = -1
    }
}
