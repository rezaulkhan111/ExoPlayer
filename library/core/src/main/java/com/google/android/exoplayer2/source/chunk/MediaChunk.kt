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

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.util.Assertions

/** An abstract base class for [Chunk]s that contain media samples. */
abstract class MediaChunk(
    dataSource: DataSource,
    dataSpec: DataSpec,
    trackFormat: Format,
    trackSelectionReason: Int,
    trackSelectionData: Any?,
    startTimeUs: Long,
    endTimeUs: Long,
    /** The chunk index, or [C.INDEX_UNSET] if it is not known. */
    @JvmField val chunkIndex: Long
) : Chunk(
    dataSource,
    dataSpec,
    C.DATA_TYPE_MEDIA,
    trackFormat,
    trackSelectionReason,
    trackSelectionData,
    startTimeUs,
    endTimeUs
) {

    init {
        Assertions.checkNotNull(trackFormat)
    }

    /** Returns the next chunk index or [C.INDEX_UNSET] if it is not known. */
    open fun getNextChunkIndex(): Long {
        return if (chunkIndex != C.INDEX_UNSET.toLong()) chunkIndex + 1 else C.INDEX_UNSET.toLong()
    }

    /** Returns whether the chunk has been fully loaded. */
    abstract fun isLoadCompleted(): Boolean
}
