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
import com.google.android.exoplayer2.extractor.DefaultExtractorInput
import com.google.android.exoplayer2.extractor.Extractor
import com.google.android.exoplayer2.extractor.ExtractorInput
import com.google.android.exoplayer2.source.chunk.ChunkExtractor.TrackOutputProvider
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSourceUtil
import com.google.android.exoplayer2.upstream.DataSpec
import java.io.IOException

/**
 * A [Chunk] that uses an [Extractor] to decode initialization data for single track.
 */
class InitializationChunk(
    dataSource: DataSource,
    dataSpec: DataSpec,
    trackFormat: Format,
    trackSelectionReason: Int,
    trackSelectionData: Any?,
    private val chunkExtractor: ChunkExtractor,
) : Chunk(
    dataSource,
    dataSpec,
    C.DATA_TYPE_MEDIA_INITIALIZATION,
    trackFormat,
    trackSelectionReason,
    trackSelectionData,
    C.TIME_UNSET,
    C.TIME_UNSET,
) {

    private var trackOutputProvider: TrackOutputProvider? = null
    private var nextLoadPosition: Long = 0
    @Volatile private var loadCanceled: Boolean = false

    /**
     * Initializes the chunk for loading, setting a [TrackOutputProvider] for track outputs to
     * which formats will be written as they are loaded.
     *
     * @param trackOutputProvider The [TrackOutputProvider] for track outputs to which formats
     *     will be written as they are loaded.
     */
    fun init(trackOutputProvider: TrackOutputProvider) {
        this.trackOutputProvider = trackOutputProvider
    }

    // Loadable implementation.

    override fun cancelLoad() {
        loadCanceled = true
    }

    @Throws(IOException::class)
    override fun load() {
        if (nextLoadPosition == 0L) {
            chunkExtractor.init(
                trackOutputProvider, /* startTimeUs= */ C.TIME_UNSET, /* endTimeUs= */ C.TIME_UNSET
            )
        }
        try {
            // Create and open the input.
            val loadDataSpec = dataSpec.subrange(nextLoadPosition)
            val input: ExtractorInput =
                DefaultExtractorInput(
                    dataSource, loadDataSpec.position, dataSource.open(loadDataSpec)
                )
            // Load and decode the initialization data.
            try {
                while (!loadCanceled && chunkExtractor.read(input)) {
                    // Do nothing.
                }
            } finally {
                nextLoadPosition = input.position - dataSpec.position
            }
        } finally {
            DataSourceUtil.closeQuietly(dataSource)
        }
    }
}
