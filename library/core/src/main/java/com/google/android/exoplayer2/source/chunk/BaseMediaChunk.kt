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
import com.google.android.exoplayer2.util.Assertions.checkStateNotNull

/** A base implementation of [MediaChunk] that outputs to a [BaseMediaChunkOutput]. */
abstract class BaseMediaChunk(
    dataSource: DataSource,
    dataSpec: DataSpec,
    trackFormat: Format,
    trackSelectionReason: Int,
    trackSelectionData: Any?,
    startTimeUs: Long,
    endTimeUs: Long,
    /**
     * The time from which output will begin, or [C.TIME_UNSET] if output will begin from the
     * start of the chunk.
     */
    @JvmField val clippedStartTimeUs: Long,
    /**
     * The time from which output will end, or [C.TIME_UNSET] if output will end at the end of
     * the chunk.
     */
    @JvmField val clippedEndTimeUs: Long,
    chunkIndex: Long,
) : MediaChunk(
    dataSource,
    dataSpec,
    trackFormat,
    trackSelectionReason,
    trackSelectionData,
    startTimeUs,
    endTimeUs,
    chunkIndex,
) {

    private var output: BaseMediaChunkOutput? = null
    private var firstSampleIndices: IntArray? = null

    /**
     * Initializes the chunk for loading, setting the [BaseMediaChunkOutput] that will receive
     * samples as they are loaded.
     *
     * @param output The output that will receive the loaded media samples.
     */
    open fun init(output: BaseMediaChunkOutput) {
        this.output = output
        firstSampleIndices = output.getWriteIndices()
    }

    /**
     * Returns the index of the first sample in the specified track of the output that will originate
     * from this chunk.
     */
    fun getFirstSampleIndex(trackIndex: Int): Int {
        return checkStateNotNull(firstSampleIndices)!![trackIndex]
    }

    /** Returns the output most recently passed to [init]. */
    protected fun getOutput(): BaseMediaChunkOutput {
        return checkStateNotNull(output)!!
    }
}
