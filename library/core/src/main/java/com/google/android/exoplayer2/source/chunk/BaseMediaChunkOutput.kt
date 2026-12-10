/*
 * Copyright (C) 2017 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.android.exoplayer2.source.chunk

import com.google.android.exoplayer2.C.TrackType
import com.google.android.exoplayer2.extractor.DummyTrackOutput
import com.google.android.exoplayer2.extractor.TrackOutput
import com.google.android.exoplayer2.source.SampleQueue
import com.google.android.exoplayer2.source.chunk.ChunkExtractor.TrackOutputProvider
import com.google.android.exoplayer2.util.Log

/**
 * A [TrackOutputProvider] that provides [TrackOutput]s based on a
 * predefined mapping from track type to output.
 *
 * @param trackTypes The track types of the individual track outputs.
 * @param sampleQueues The individual sample queues.
 */
class BaseMediaChunkOutput(
    private val trackTypes: IntArray,
    private val sampleQueues: Array<SampleQueue>,
) : TrackOutputProvider {

    override fun track(id: Int, @TrackType type: Int): TrackOutput {
        for (i in trackTypes.indices) {
            if (type == trackTypes[i]) {
                return sampleQueues[i]
            }
        }
        Log.e(TAG, "Unmatched track of type: $type")
        return DummyTrackOutput()
    }

    /** Returns the current absolute write indices of the individual sample queues. */
    fun getWriteIndices(): IntArray {
        val writeIndices = IntArray(sampleQueues.size)
        for (i in sampleQueues.indices) {
            writeIndices[i] = sampleQueues[i].getWriteIndex()
        }
        return writeIndices
    }

    /**
     * Sets an offset that will be added to the timestamps (and sub-sample timestamps) of samples
     * subsequently written to the sample queues.
     */
    fun setSampleOffsetUs(sampleOffsetUs: Long) {
        for (sampleQueue in sampleQueues) {
            sampleQueue.setSampleOffsetUs(sampleOffsetUs)
        }
    }

    companion object {
        private const val TAG = "BaseMediaChunkOutput"
    }
}
