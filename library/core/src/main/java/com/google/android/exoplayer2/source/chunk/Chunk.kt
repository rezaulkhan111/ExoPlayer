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
package com.google.android.exoplayer2.source.chunk

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.source.LoadEventInfo
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.Loader.Loadable
import com.google.android.exoplayer2.upstream.StatsDataSource
import com.google.android.exoplayer2.util.Assertions

/**
 * An abstract base class for [Loadable] implementations that load chunks of data required for
 * the playback of streams.
 */
abstract class Chunk(
    dataSource: DataSource,
    dataSpec: DataSpec,
    /** The [C.DataType data type] of the chunk. For reporting only. */
    @JvmField val type: Int,
    /** The format of the track to which this chunk belongs. */
    @JvmField val trackFormat: Format?,
    /**
     * One of the [selection reasons][C.SelectionReason] if the chunk belongs to a track. [
     * C.SELECTION_REASON_UNKNOWN] if the chunk does not belong to a track, or if the selection reason
     * is unknown.
     */
    @JvmField val trackSelectionReason: Int,
    /**
     * Optional data associated with the selection of the track to which this chunk belongs. Null if
     * the chunk does not belong to a track, or if there is no associated track selection data.
     */
    @JvmField val trackSelectionData: Any?,
    /**
     * The start time of the media contained by the chunk, or [C.TIME_UNSET] if the data being
     * loaded does not contain media samples.
     */
    @JvmField val startTimeUs: Long,
    /**
     * The end time of the media contained by the chunk, or [C.TIME_UNSET] if the data being
     * loaded does not contain media samples.
     */
    @JvmField val endTimeUs: Long,
) : Loadable {

    /** Identifies the load task for this loadable. */
    @JvmField
    val loadTaskId: Long = LoadEventInfo.getNewId()

    /** The [DataSpec] that defines the data to be loaded. */
    @JvmField
    val dataSpec: DataSpec = Assertions.checkNotNull(dataSpec)!!

    @JvmField
    protected val dataSource: StatsDataSource = StatsDataSource(dataSource)

    /** Returns the duration of the chunk in microseconds. */
    val durationUs: Long
        get() = endTimeUs - startTimeUs

    /**
     * Returns the number of bytes that have been loaded. Must only be called after the load
     * completed, failed, or was canceled.
     */
    fun bytesLoaded(): Long {
        return dataSource.bytesRead
    }

    /**
     * Returns the [Uri] associated with the last [DataSource.open] call. If redirection
     * occurred, this is the redirected uri. Must only be called after the load completed, failed, or
     * was canceled.
     *
     * @see DataSource.getUri
     */
    val uri: Uri?
        get() = dataSource.lastOpenedUri

    /**
     * Returns the response headers associated with the last [DataSource.open] call. Must only
     * be called after the load completed, failed, or was canceled.
     *
     * @see DataSource.getResponseHeaders
     */
    val responseHeaders: Map<String, List<String>>
        get() = dataSource.lastResponseHeaders
}
