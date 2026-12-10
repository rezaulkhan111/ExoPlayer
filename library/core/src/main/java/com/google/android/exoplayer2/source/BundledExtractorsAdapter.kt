/*
 * Copyright (C) 2020 The Android Open Source Project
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
import com.google.android.exoplayer2.extractor.DefaultExtractorInput
import com.google.android.exoplayer2.extractor.Extractor
import com.google.android.exoplayer2.extractor.ExtractorInput
import com.google.android.exoplayer2.extractor.ExtractorOutput
import com.google.android.exoplayer2.extractor.ExtractorsFactory
import com.google.android.exoplayer2.extractor.PositionHolder
import com.google.android.exoplayer2.extractor.mp3.Mp3Extractor
import com.google.android.exoplayer2.upstream.DataReader
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Util
import java.io.EOFException
import java.io.IOException

/**
 * [ProgressiveMediaExtractor] built on top of [Extractor] instances, whose
 * implementation classes are bundled in the app.
 */
class BundledExtractorsAdapter(
    private val extractorsFactory: ExtractorsFactory,
) : ProgressiveMediaExtractor {

    private var extractor: Extractor? = null
    private var extractorInput: ExtractorInput? = null

    @Throws(IOException::class)
    override fun init(
        dataReader: DataReader?,
        uri: Uri?,
        responseHeaders: Map<String?, List<String?>?>?,
        position: Long,
        length: Long,
        output: ExtractorOutput?,
    ) {
        val extractorInput = DefaultExtractorInput(checkNotNull(dataReader)!!, position, length)
        this.extractorInput = extractorInput
        if (extractor != null) {
            return
        }
        val extractors = checkNotNull(extractorsFactory.createExtractors(checkNotNull(uri)!!, responseHeaders))!!
        if (extractors.size == 1) {
            this.extractor = extractors[0]
        } else {
            for (extractor in extractors) {
                try {
                    if (checkNotNull(extractor)!!.sniff(extractorInput)) {
                        this.extractor = extractor
                        break
                    }
                } catch (_: EOFException) {
                    // Do nothing.
                } finally {
                    Assertions.checkState((this.extractor != null) || (extractorInput.position == position))
                    extractorInput.resetPeekPosition()
                }
            }
            if (extractor == null) {
                @Suppress("UNCHECKED_CAST")
                throw UnrecognizedInputFormatException(
                    "None of the available extractors (" +
                        Util.getCommaDelimitedSimpleClassNames(extractors as Array<Any>) +
                        ") could read the stream.",
                    checkNotNull(uri)!!,
                )
            }
        }
        extractor!!.init(checkNotNull(output)!!)
    }

    override fun release() {
        if (extractor != null) {
            extractor!!.release()
            extractor = null
        }
        extractorInput = null
    }

    override fun disableSeekingOnMp3Streams() {
        (extractor as? Mp3Extractor)?.disableSeeking()
    }

    override fun getCurrentInputPosition(): Long {
        return extractorInput?.position ?: C.POSITION_UNSET.toLong()
    }

    override fun seek(position: Long, seekTimeUs: Long) {
        checkNotNull(extractor)!!.seek(position, seekTimeUs)
    }

    @Throws(IOException::class)
    override fun read(positionHolder: PositionHolder?): Int {
        return checkNotNull(extractor)!!
            .read(checkNotNull(extractorInput)!!, checkNotNull(positionHolder)!!)
    }
}
