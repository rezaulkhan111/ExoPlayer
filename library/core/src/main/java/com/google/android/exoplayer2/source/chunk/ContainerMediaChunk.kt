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

/** A [BaseMediaChunk] that uses an [Extractor] to decode sample data. */
open class ContainerMediaChunk(
    dataSource: DataSource,
    dataSpec: DataSpec,
    trackFormat: Format,
    trackSelectionReason: Int,
    trackSelectionData: Any?,
    startTimeUs: Long,
    endTimeUs: Long,
    clippedStartTimeUs: Long,
    clippedEndTimeUs: Long,
    chunkIndex: Long,
    private val chunkCount: Int,
    private val sampleOffsetUs: Long,
    private val chunkExtractor: ChunkExtractor
) : BaseMediaChunk(
    dataSource,
    dataSpec,
    trackFormat,
    trackSelectionReason,
    trackSelectionData,
    startTimeUs,
    endTimeUs,
    clippedStartTimeUs,
    clippedEndTimeUs,
    chunkIndex
) {

    private var nextLoadPosition: Long = 0
    @Volatile private var loadCanceled: Boolean = false
    private var loadCompleted: Boolean = false

    override fun getNextChunkIndex(): Long {
        return chunkIndex + chunkCount
    }

    override fun isLoadCompleted(): Boolean {
        return loadCompleted
    }

    // Loadable implementation.

    override fun cancelLoad() {
        loadCanceled = true
    }

    @Throws(IOException::class)
    override fun load() {
        if (nextLoadPosition == 0L) {
            // Configure the output and set it as the target for the extractor wrapper.
            val output = getOutput()
            output.setSampleOffsetUs(sampleOffsetUs)
            chunkExtractor.init(
                getTrackOutputProvider(output),
                if (clippedStartTimeUs == C.TIME_UNSET) C.TIME_UNSET else clippedStartTimeUs - sampleOffsetUs,
                if (clippedEndTimeUs == C.TIME_UNSET) C.TIME_UNSET else clippedEndTimeUs - sampleOffsetUs
            )
        }
        try {
            // Create and open the input.
            val loadDataSpec = dataSpec.subrange(nextLoadPosition)
            val input: ExtractorInput =
                DefaultExtractorInput(
                    dataSource, loadDataSpec.position, dataSource.open(loadDataSpec)
                )
            // Load and decode the sample data.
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
        loadCompleted = !loadCanceled
    }

    /**
     * Returns the [TrackOutputProvider] to be used by the wrapped extractor.
     *
     * @param baseMediaChunkOutput The [BaseMediaChunkOutput] most recently passed to [init].
     * @return A [TrackOutputProvider] to be used by the wrapped extractor.
     */
    protected open fun getTrackOutputProvider(baseMediaChunkOutput: BaseMediaChunkOutput): TrackOutputProvider {
        return baseMediaChunkOutput
    }
}
