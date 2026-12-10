/*
 * Copyright (C) 2019 The Android Open Source Project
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
package com.google.android.exoplayer2.source

import android.net.Uri
import com.google.android.exoplayer2.upstream.DataSpec
import java.util.concurrent.atomic.AtomicLong

/** [MediaSource] load event information. */
class LoadEventInfo(
    /** Identifies the load task to which this event corresponds. */
    @JvmField val loadTaskId: Long,
    /** Defines the requested data. */
    @JvmField val dataSpec: DataSpec,
    /**
     * The [Uri] from which data is being read. The uri will be identical to the one in [ ][dataSpec].uri unless redirection has occurred. If redirection has occurred, this is the uri
     * after redirection.
     */
    @JvmField val uri: Uri,
    /** The response headers associated with the load, or an empty map if unavailable. */
    @JvmField val responseHeaders: Map<String, List<String>>,
    /** The value of [android.os.SystemClock.elapsedRealtime] at the time of the load event. */
    @JvmField val elapsedRealtimeMs: Long,
    /** The duration of the load up to the event time. */
    @JvmField val loadDurationMs: Long,
    /** The number of bytes that were loaded up to the event time. */
    @JvmField val bytesLoaded: Long,
) {
    /**
     * Equivalent to [LoadEventInfo(loadTaskId, dataSpec, dataSpec.uri, emptyMap(), elapsedRealtimeMs, 0, 0)][LoadEventInfo].
     */
    constructor(
        loadTaskId: Long,
        dataSpec: DataSpec,
        elapsedRealtimeMs: Long,
    ) : this(
        loadTaskId,
        dataSpec,
        dataSpec.uri,
        emptyMap(),
        elapsedRealtimeMs,
        /* loadDurationMs= */ 0,
        /* bytesLoaded= */ 0,
    )

    companion object {
        /** Used for the generation of unique ids. */
        private val idSource = AtomicLong()

        /** Returns a non-negative identifier which is unique to the JVM instance. */
        @JvmStatic
        fun getNewId(): Long {
            return idSource.getAndIncrement()
        }
    }
}
