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
import com.google.android.exoplayer2.extractor.ExtractorInput
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSourceUtil
import com.google.android.exoplayer2.upstream.DataSpec
import java.io.IOException

/** A [BaseMediaChunk] for chunks consisting of a single raw sample. */
class SingleSampleMediaChunk(
    dataSource: DataSource,
    dataSpec: DataSpec,
    trackFormat: Format,
    trackSelectionReason: Int,
    trackSelectionData: Any?,
    startTimeUs: Long,
    endTimeUs: Long,
    chunkIndex: Long,
    private val trackType: Int,
    private val sampleFormat: Format,
) : BaseMediaChunk(
    dataSource,
    dataSpec,
    trackFormat,
    trackSelectionReason,
    trackSelectionData,
    startTimeUs,
    endTimeUs,
    /* clippedStartTimeUs= */ C.TIME_UNSET,
    /* clippedEndTimeUs= */ C.TIME_UNSET,
    chunkIndex,
) {

    private var nextLoadPosition: Long = 0
    private var loadCompleted: Boolean = false

    override fun isLoadCompleted(): Boolean {
        return loadCompleted
    }

    // Loadable implementation.

    override fun cancelLoad() {
        // Do nothing.
    }

    @Throws(IOException::class)
    override fun load() {
        val output = getOutput()
        output.setSampleOffsetUs(0)
        val trackOutput = output.track(0, trackType)
        trackOutput.format(sampleFormat)
        try {
            // Create and open the input.
            val loadDataSpec = dataSpec.subrange(nextLoadPosition)
            var length = dataSource.open(loadDataSpec)
            if (length != C.LENGTH_UNSET.toLong()) {
                length += nextLoadPosition
            }
            val extractorInput: ExtractorInput =
                DefaultExtractorInput(dataSource, nextLoadPosition, length)
            // Load the sample data.
            var result = 0
            while (result != C.RESULT_END_OF_INPUT) {
                nextLoadPosition += result
                result = trackOutput.sampleData(extractorInput, Int.MAX_VALUE, true)
            }
            val sampleSize = nextLoadPosition.toInt()
            trackOutput.sampleMetadata(startTimeUs, C.BUFFER_FLAG_KEY_FRAME, sampleSize, 0, null)
        } finally {
            DataSourceUtil.closeQuietly(dataSource)
        }
        loadCompleted = true
    }
}
