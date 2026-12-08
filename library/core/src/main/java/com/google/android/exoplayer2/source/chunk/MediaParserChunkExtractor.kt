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
package com.google.android.exoplayer2.source.chunk

import android.annotation.SuppressLint
import android.media.MediaFormat
import android.media.MediaParser
import androidx.annotation.RequiresApi
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.analytics.PlayerId
import com.google.android.exoplayer2.extractor.ChunkIndex
import com.google.android.exoplayer2.extractor.DummyTrackOutput
import com.google.android.exoplayer2.extractor.ExtractorInput
import com.google.android.exoplayer2.extractor.ExtractorOutput
import com.google.android.exoplayer2.extractor.SeekMap
import com.google.android.exoplayer2.extractor.TrackOutput
import com.google.android.exoplayer2.source.chunk.ChunkExtractor.TrackOutputProvider
import com.google.android.exoplayer2.source.mediaparser.InputReaderAdapterV30
import com.google.android.exoplayer2.source.mediaparser.MediaParserUtil
import com.google.android.exoplayer2.source.mediaparser.MediaParserUtil.PARAMETER_EAGERLY_EXPOSE_TRACK_TYPE
import com.google.android.exoplayer2.source.mediaparser.MediaParserUtil.PARAMETER_EXPOSE_CAPTION_FORMATS
import com.google.android.exoplayer2.source.mediaparser.MediaParserUtil.PARAMETER_EXPOSE_CHUNK_INDEX_AS_MEDIA_FORMAT
import com.google.android.exoplayer2.source.mediaparser.MediaParserUtil.PARAMETER_EXPOSE_DUMMY_SEEK_MAP
import com.google.android.exoplayer2.source.mediaparser.MediaParserUtil.PARAMETER_INCLUDE_SUPPLEMENTAL_DATA
import com.google.android.exoplayer2.source.mediaparser.MediaParserUtil.PARAMETER_IN_BAND_CRYPTO_INFO
import com.google.android.exoplayer2.source.mediaparser.MediaParserUtil.PARAMETER_OVERRIDE_IN_BAND_CAPTION_DECLARATIONS
import com.google.android.exoplayer2.source.mediaparser.OutputConsumerAdapterV30
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.Util
import java.io.IOException

/** [ChunkExtractor] implemented on top of the platform's [MediaParser]. */
@RequiresApi(30)
class MediaParserChunkExtractor @SuppressLint("WrongConstant", "NewApi") constructor(
    primaryTrackType: Int,
    manifestFormat: Format,
    closedCaptionFormats: List<Format>,
    playerId: PlayerId,
) : ChunkExtractor {

    companion object {
        // Maximum TAG length is 23 characters.
        private const val TAG = "MediaPrsrChunkExtractor"

        @JvmField
        val FACTORY: ChunkExtractor.Factory =
            object : ChunkExtractor.Factory {
                override fun createProgressiveMediaExtractor(
                    primaryTrackType: Int,
                    representationFormat: Format?,
                    enableEventMessageTrack: Boolean,
                    closedCaptionFormats: List<Format?>?,
                    playerEmsgTrackOutput: TrackOutput?,
                    playerId: PlayerId?
                ): ChunkExtractor? {
                    if (!MimeTypes.isText(representationFormat!!.containerMimeType)) {
                        // Container is either Matroska or Fragmented MP4.
                        @Suppress("UNCHECKED_CAST")
                        return MediaParserChunkExtractor(
                            primaryTrackType,
                            representationFormat,
                            (closedCaptionFormats ?: emptyList<Format>()) as List<Format>,
                            playerId!!
                        )
                    } else {
                        // This is either RAWCC (unsupported) or a text track that does not require an extractor.
                        Log.w(TAG, "Ignoring an unsupported text track.")
                        return null
                    }
                }
            }
    }

    private val outputConsumerAdapter: OutputConsumerAdapterV30 =
        OutputConsumerAdapterV30(manifestFormat, primaryTrackType, /* expectDummySeekMap= */ true)
    private val inputReaderAdapter: InputReaderAdapterV30 = InputReaderAdapterV30()
    private val mediaParser: MediaParser
    private val trackOutputProviderAdapter: TrackOutputProviderAdapter = TrackOutputProviderAdapter()
    private val dummyTrackOutput: DummyTrackOutput = DummyTrackOutput()
    private var pendingSeekUs: Long = C.TIME_UNSET
    private var trackOutputProvider: TrackOutputProvider? = null
    private var sampleFormats: Array<Format?>? = null

    init {
        val mimeType = Assertions.checkNotNull(manifestFormat.containerMimeType)
        val parserName =
            if (MimeTypes.isMatroska(mimeType)) {
                MediaParser.PARSER_NAME_MATROSKA
            } else {
                MediaParser.PARSER_NAME_FMP4
            }
        outputConsumerAdapter.setSelectedParserName(parserName)
        mediaParser = MediaParser.createByName(parserName, outputConsumerAdapter)
        mediaParser.setParameter(MediaParser.PARAMETER_MATROSKA_DISABLE_CUES_SEEKING, true)
        mediaParser.setParameter(PARAMETER_IN_BAND_CRYPTO_INFO, true)
        mediaParser.setParameter(PARAMETER_INCLUDE_SUPPLEMENTAL_DATA, true)
        mediaParser.setParameter(PARAMETER_EAGERLY_EXPOSE_TRACK_TYPE, true)
        mediaParser.setParameter(PARAMETER_EXPOSE_DUMMY_SEEK_MAP, true)
        mediaParser.setParameter(PARAMETER_EXPOSE_CHUNK_INDEX_AS_MEDIA_FORMAT, true)
        mediaParser.setParameter(PARAMETER_OVERRIDE_IN_BAND_CAPTION_DECLARATIONS, true)
        val closedCaptionMediaFormats = ArrayList<MediaFormat>()
        for (i in closedCaptionFormats.indices) {
            closedCaptionMediaFormats.add(
                MediaParserUtil.toCaptionsMediaFormat(closedCaptionFormats[i])
            )
        }
        mediaParser.setParameter(PARAMETER_EXPOSE_CAPTION_FORMATS, closedCaptionMediaFormats)
        if (Util.SDK_INT >= 31) {
            MediaParserUtil.setLogSessionIdOnMediaParser(mediaParser, playerId)
        }
        outputConsumerAdapter.setMuxedCaptionFormats(closedCaptionFormats)
    }

    // ChunkExtractor implementation.

    override fun init(
        trackOutputProvider: TrackOutputProvider?,
        startTimeUs: Long,
        endTimeUs: Long
    ) {
        this.trackOutputProvider = trackOutputProvider
        outputConsumerAdapter.setSampleTimestampUpperLimitFilterUs(endTimeUs)
        outputConsumerAdapter.setExtractorOutput(trackOutputProviderAdapter)
        pendingSeekUs = startTimeUs
    }

    override fun release() {
        mediaParser.release()
    }

    @Throws(IOException::class)
    override fun read(input: ExtractorInput?): Boolean {
        maybeExecutePendingSeek()
        inputReaderAdapter.setDataReader(input!!, input.length)
        return mediaParser.advance(inputReaderAdapter)
    }

    override fun getChunkIndex(): ChunkIndex? {
        return outputConsumerAdapter.chunkIndex
    }

    override fun getSampleFormats(): Array<Format?>? {
        return sampleFormats
    }

    // Internal methods.

    private fun maybeExecutePendingSeek() {
        val dummySeekMap = outputConsumerAdapter.dummySeekMap
        if (pendingSeekUs != C.TIME_UNSET && dummySeekMap != null) {
            mediaParser.seek(dummySeekMap.getSeekPoints(pendingSeekUs).first)
            pendingSeekUs = C.TIME_UNSET
        }
    }

    // Internal classes.

    private inner class TrackOutputProviderAdapter : ExtractorOutput {

        override fun track(id: Int, type: Int): TrackOutput {
            return trackOutputProvider?.track(id, type) ?: dummyTrackOutput
        }

        override fun endTracks() {
            // Imitate BundledChunkExtractor behavior, which captures a sample format snapshot when
            // endTracks is called.
            @Suppress("UNCHECKED_CAST")
            sampleFormats = outputConsumerAdapter.getSampleFormats() as Array<Format?>?
        }

        override fun seekMap(seekMap: SeekMap?) {
            // Do nothing.
        }
    }
}
