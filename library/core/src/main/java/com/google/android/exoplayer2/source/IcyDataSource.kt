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
package com.google.android.exoplayer2.source

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.ParsableByteArray
import java.io.IOException
import kotlin.math.min

/**
 * Splits ICY stream metadata out from a stream.
 *
 * Note: [open] and [close] are not supported. This implementation is
 * intended to wrap upstream [DataSource] instances that are opened and closed directly.
 */
internal class IcyDataSource(
    private val upstream: DataSource,
    private val metadataIntervalBytes: Int,
    private val listener: Listener,
) : DataSource {

    fun interface Listener {
        /** Called when ICY stream metadata has been split from the stream. */
        fun onIcyMetadata(metadata: ParsableByteArray)
    }

    private val metadataLengthByteHolder = ByteArray(1)
    private var bytesUntilMetadata: Int

    init {
        Assertions.checkArgument(metadataIntervalBytes > 0)
        bytesUntilMetadata = metadataIntervalBytes
    }

    override fun addTransferListener(transferListener: TransferListener?) {
        Assertions.checkNotNull(transferListener)
        upstream.addTransferListener(transferListener!!)
    }

    override fun open(dataSpec: DataSpec?): Long {
        throw UnsupportedOperationException()
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray?, offset: Int, length: Int): Int {
        if (bytesUntilMetadata == 0) {
            bytesUntilMetadata = if (readMetadata()) {
                metadataIntervalBytes
            } else {
                return C.RESULT_END_OF_INPUT
            }
        }
        val bytesRead = upstream.read(buffer!!, offset, min(bytesUntilMetadata, length))
        if (bytesRead != C.RESULT_END_OF_INPUT) {
            bytesUntilMetadata -= bytesRead
        }
        return bytesRead
    }

    override fun getUri(): Uri? {
        return upstream.getUri()
    }

    override fun getResponseHeaders(): Map<String?, List<String?>?> {
        return upstream.getResponseHeaders() ?: emptyMap()
    }

    override fun close() {
        throw UnsupportedOperationException()
    }

    @Throws(IOException::class)
    private fun readMetadata(): Boolean {
        var bytesRead = upstream.read(metadataLengthByteHolder, 0, 1)
        if (bytesRead == C.RESULT_END_OF_INPUT) {
            return false
        }
        var metadataLength = (metadataLengthByteHolder[0].toInt() and 0xFF) shl 4
        if (metadataLength == 0) {
            return true
        }

        var offset = 0
        var lengthRemaining = metadataLength
        val metadata = ByteArray(metadataLength)
        while (lengthRemaining > 0) {
            bytesRead = upstream.read(metadata, offset, lengthRemaining)
            if (bytesRead == C.RESULT_END_OF_INPUT) {
                return false
            }
            offset += bytesRead
            lengthRemaining -= bytesRead
        }

        // Discard trailing zero bytes.
        while ((metadataLength > 0) && (metadata[metadataLength - 1] == 0.toByte())) {
            metadataLength--
        }

        if (metadataLength > 0) {
            listener.onIcyMetadata(ParsableByteArray(metadata, metadataLength))
        }
        return true
    }
}
