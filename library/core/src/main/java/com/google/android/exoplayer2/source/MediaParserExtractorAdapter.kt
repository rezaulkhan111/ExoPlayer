/*
 * Copyright 2020 The Android Open Source Project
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

import android.annotation.SuppressLint
import android.media.MediaParser
import android.net.Uri
import androidx.annotation.RequiresApi
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.analytics.PlayerId
import com.google.android.exoplayer2.extractor.Extractor
import com.google.android.exoplayer2.extractor.ExtractorOutput
import com.google.android.exoplayer2.extractor.PositionHolder
import com.google.android.exoplayer2.source.mediaparser.InputReaderAdapterV30
import com.google.android.exoplayer2.source.mediaparser.MediaParserUtil
import com.google.android.exoplayer2.source.mediaparser.MediaParserUtil.PARAMETER_EAGERLY_EXPOSE_TRACK_TYPE
import com.google.android.exoplayer2.source.mediaparser.MediaParserUtil.PARAMETER_INCLUDE_SUPPLEMENTAL_DATA
import com.google.android.exoplayer2.source.mediaparser.MediaParserUtil.PARAMETER_IN_BAND_CRYPTO_INFO
import com.google.android.exoplayer2.source.mediaparser.OutputConsumerAdapterV30
import com.google.android.exoplayer2.upstream.DataReader
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Util
import java.io.IOException

/** [ProgressiveMediaExtractor] implemented on top of the platform's [MediaParser]. */
@RequiresApi(30)
class MediaParserExtractorAdapter @SuppressLint("WrongConstant") constructor(playerId: PlayerId) :
    ProgressiveMediaExtractor {

    private val outputConsumerAdapter: OutputConsumerAdapterV30 = OutputConsumerAdapterV30()
    private val inputReaderAdapter: InputReaderAdapterV30 = InputReaderAdapterV30()
    private val mediaParser: MediaParser = MediaParser.create(outputConsumerAdapter)
    private var parserName: String

    init {
        mediaParser.setParameter(PARAMETER_EAGERLY_EXPOSE_TRACK_TYPE, true)
        mediaParser.setParameter(PARAMETER_IN_BAND_CRYPTO_INFO, true)
        mediaParser.setParameter(PARAMETER_INCLUDE_SUPPLEMENTAL_DATA, true)
        parserName = MediaParser.PARSER_NAME_UNKNOWN
        if (Util.SDK_INT >= 31) {
            @Suppress("NewApi")
            MediaParserUtil.setLogSessionIdOnMediaParser(mediaParser, playerId)
        }
    }

    @Throws(IOException::class)
    override fun init(
        dataReader: DataReader?,
        uri: Uri?,
        responseHeaders: Map<String?, List<String?>?>?,
        position: Long,
        length: Long,
        output: ExtractorOutput?,
    ) {
        outputConsumerAdapter.setExtractorOutput(checkNotNull(output)!!)
        inputReaderAdapter.setDataReader(checkNotNull(dataReader)!!, length)
        inputReaderAdapter.setCurrentPosition(position)
        val currentParserName = mediaParser.parserName
        if (MediaParser.PARSER_NAME_UNKNOWN == currentParserName) {
            // We need to sniff.
            mediaParser.advance(inputReaderAdapter)
            parserName = mediaParser.parserName
            outputConsumerAdapter.setSelectedParserName(parserName)
        } else if (currentParserName != parserName) {
            // The parser was created by name.
            parserName = mediaParser.parserName
            outputConsumerAdapter.setSelectedParserName(parserName)
        } else {
            // The parser implementation has already been selected. Do nothing.
        }
    }

    override fun release() {
        mediaParser.release()
    }

    override fun disableSeekingOnMp3Streams() {
        if (MediaParser.PARSER_NAME_MP3 == parserName) {
            outputConsumerAdapter.disableSeeking()
        }
    }

    override fun getCurrentInputPosition(): Long {
        return inputReaderAdapter.position
    }

    override fun seek(position: Long, seekTimeUs: Long) {
        inputReaderAdapter.setCurrentPosition(position)
        val seekPoints = outputConsumerAdapter.getSeekPoints(seekTimeUs)
        mediaParser.seek(if (seekPoints.second.position == position) seekPoints.second else seekPoints.first)
    }

    @Throws(IOException::class)
    override fun read(positionHolder: PositionHolder?): Int {
        val shouldContinue = mediaParser.advance(inputReaderAdapter)
        val holder = checkNotNull(positionHolder)!!
        holder.position = inputReaderAdapter.getAndResetSeekPosition()
        return if (!shouldContinue) {
            Extractor.RESULT_END_OF_INPUT
        } else if (holder.position != C.POSITION_UNSET.toLong()) {
            Extractor.RESULT_SEEK
        } else {
            Extractor.RESULT_CONTINUE
        }
    }

    companion object {
        /**
         * A [ProgressiveMediaExtractor.Factory] for instances of this class, which rely on platform
         * extractors through [MediaParser].
         */
        @JvmField
        val FACTORY: ProgressiveMediaExtractor.Factory =
            object : ProgressiveMediaExtractor.Factory {
                override fun createProgressiveMediaExtractor(playerId: PlayerId?): ProgressiveMediaExtractor {
                    return MediaParserExtractorAdapter(checkNotNull(playerId)!!)
                }
            }
    }
}
