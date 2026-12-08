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
import com.google.android.exoplayer2.upstream.DataSourceUtil
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.util.Util
import java.io.IOException

/**
 * A base class for [Chunk] implementations where the data should be loaded into a `byte[]`
 * before being consumed.
 */
abstract class DataChunk(
    dataSource: DataSource,
    dataSpec: DataSpec,
    type: Int,
    trackFormat: Format?,
    trackSelectionReason: Int,
    trackSelectionData: Any?,
    data: ByteArray?
) : Chunk(
    dataSource,
    dataSpec,
    type,
    trackFormat,
    trackSelectionReason,
    trackSelectionData,
    C.TIME_UNSET,
    C.TIME_UNSET
) {

    private companion object {
        private const val READ_GRANULARITY = 16 * 1024
    }

    private var data: ByteArray = data ?: Util.EMPTY_BYTE_ARRAY
    @Volatile private var loadCanceled: Boolean = false

    /**
     * Returns the array in which the data is held.
     *
     * <p>This method should be used for recycling the holder only, and not for reading the data.
     *
     * @return The array in which the data is held.
     */
    fun getDataHolder(): ByteArray {
        return data
    }

    // Loadable implementation

    final override fun cancelLoad() {
        loadCanceled = true
    }

    @Throws(IOException::class)
    final override fun load() {
        try {
            dataSource.open(dataSpec)
            var limit = 0
            var bytesRead = 0
            while (bytesRead != C.RESULT_END_OF_INPUT && !loadCanceled) {
                maybeExpandData(limit)
                bytesRead = dataSource.read(data, limit, READ_GRANULARITY)
                if (bytesRead != -1) {
                    limit += bytesRead
                }
            }
            if (!loadCanceled) {
                consume(data, limit)
            }
        } finally {
            DataSourceUtil.closeQuietly(dataSource)
        }
    }

    /**
     * Called by [load]. Implementations should override this method to consume the loaded
     * data.
     *
     * @param data An array containing the data.
     * @param limit The limit of the data.
     * @throws IOException If an error occurs consuming the loaded data.
     */
    @Throws(IOException::class)
    protected abstract fun consume(data: ByteArray, limit: Int)

    private fun maybeExpandData(limit: Int) {
        if (data.size < limit + READ_GRANULARITY) {
            // The new length is calculated as (data.size + READ_GRANULARITY) rather than
            // (limit + READ_GRANULARITY) in order to avoid small increments in the length.
            data = data.copyOf(data.size + READ_GRANULARITY)
        }
    }
}
