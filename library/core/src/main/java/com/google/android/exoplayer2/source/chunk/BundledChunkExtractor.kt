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

import android.util.SparseArray
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.C.TrackType
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.analytics.PlayerId
import com.google.android.exoplayer2.extractor.ChunkIndex
import com.google.android.exoplayer2.extractor.DummyTrackOutput
import com.google.android.exoplayer2.extractor.Extractor
import com.google.android.exoplayer2.extractor.ExtractorInput
import com.google.android.exoplayer2.extractor.ExtractorOutput
import com.google.android.exoplayer2.extractor.PositionHolder
import com.google.android.exoplayer2.extractor.SeekMap
import com.google.android.exoplayer2.extractor.TrackOutput
import com.google.android.exoplayer2.extractor.mkv.MatroskaExtractor
import com.google.android.exoplayer2.extractor.mp4.FragmentedMp4Extractor
import com.google.android.exoplayer2.upstream.DataReader
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.ParsableByteArray
import java.io.IOException

/**
 * [ChunkExtractor] implementation that uses ExoPlayer app-bundled [Extractor]s.
 */
class BundledChunkExtractor(
    private val extractor: Extractor,
    @TrackType private val primaryTrackType: Int,
    private val primaryTrackManifestFormat: Format,
) : ExtractorOutput, ChunkExtractor {

    private val bindingTrackOutputs: SparseArray<BindingTrackOutput> = SparseArray()

    private var extractorInitialized: Boolean = false
    private var trackOutputProvider: ChunkExtractor.TrackOutputProvider? = null
    private var endTimeUs: Long = 0
    private var seekMap: SeekMap? = null
    private var sampleFormats: Array<Format?>? = null

    override fun getChunkIndex(): ChunkIndex? {
        return if (seekMap is ChunkIndex) seekMap as ChunkIndex else null
    }

    override fun getSampleFormats(): Array<Format?>? {
        return sampleFormats
    }

    override fun init(
        trackOutputProvider: ChunkExtractor.TrackOutputProvider?,
        startTimeUs: Long,
        endTimeUs: Long,
    ) {
        this.trackOutputProvider = trackOutputProvider
        this.endTimeUs = endTimeUs
        if (!extractorInitialized) {
            extractor.init(this)
            if (startTimeUs != C.TIME_UNSET) {
                extractor.seek(/* position= */ 0, startTimeUs)
            }
            extractorInitialized = true
        } else {
            extractor.seek(/* position= */ 0, if (startTimeUs == C.TIME_UNSET) 0 else startTimeUs)
            for (i in 0 until bindingTrackOutputs.size()) {
                bindingTrackOutputs.valueAt(i).bind(trackOutputProvider, endTimeUs)
            }
        }
    }

    override fun release() {
        extractor.release()
    }

    @Throws(IOException::class)
    override fun read(input: ExtractorInput?): Boolean {
        val result = extractor.read(checkNotNull(input), POSITION_HOLDER)
        Assertions.checkState(result != Extractor.RESULT_SEEK)
        return result == Extractor.RESULT_CONTINUE
    }

    override fun track(id: Int, type: Int): TrackOutput {
        var bindingTrackOutput = bindingTrackOutputs[id]
        if (bindingTrackOutput == null) {
            Assertions.checkState(sampleFormats == null)
            bindingTrackOutput =
                BindingTrackOutput(
                    id, type, if (type == primaryTrackType) primaryTrackManifestFormat else null,
                )
            bindingTrackOutput.bind(trackOutputProvider, endTimeUs)
            bindingTrackOutputs.put(id, bindingTrackOutput)
        }
        return bindingTrackOutput
    }

    override fun endTracks() {
        val formats = arrayOfNulls<Format>(bindingTrackOutputs.size())
        for (i in 0 until bindingTrackOutputs.size()) {
            formats[i] = checkNotNull(bindingTrackOutputs.valueAt(i).sampleFormat)
        }
        sampleFormats = formats
    }

    override fun seekMap(seekMap: SeekMap?) {
        this.seekMap = seekMap
    }

    private class BindingTrackOutput(
        private val id: Int,
        private val type: Int,
        private val manifestFormat: Format?,
    ) : TrackOutput {

        private val fakeTrackOutput: DummyTrackOutput = DummyTrackOutput()

        var sampleFormat: Format? = null
        private var trackOutput: TrackOutput? = null
        private var endTimeUs: Long = 0

        fun bind(trackOutputProvider: ChunkExtractor.TrackOutputProvider?, endTimeUs: Long) {
            if (trackOutputProvider == null) {
                trackOutput = fakeTrackOutput
                return
            }
            this.endTimeUs = endTimeUs
            trackOutput = trackOutputProvider.track(id, type)
            if (sampleFormat != null) {
                trackOutput!!.format(sampleFormat)
            }
        }

        override fun format(format: Format?) {
            val validFormat = format!!
            sampleFormat =
                manifestFormat?.let { validFormat.withManifestFormatInfo(it) } ?: validFormat
            trackOutput!!.format(sampleFormat)
        }

        @Throws(IOException::class)
        override fun sampleData(
            input: DataReader?,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int,
        ): Int {
            return trackOutput!!.sampleData(input, length, allowEndOfInput)
        }

        override fun sampleData(data: ParsableByteArray?, length: Int, sampleDataPart: Int) {
            trackOutput!!.sampleData(data, length)
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?,
        ) {
            if (endTimeUs != C.TIME_UNSET && timeUs >= endTimeUs) {
                trackOutput = fakeTrackOutput
            }
            trackOutput!!.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        }
    }

    companion object {
        @JvmField
        val FACTORY: ChunkExtractor.Factory =
            object : ChunkExtractor.Factory {
                override fun createProgressiveMediaExtractor(
                    primaryTrackType: Int,
                    representationFormat: Format?,
                    enableEventMessageTrack: Boolean,
                    closedCaptionFormats: List<Format?>?,
                    playerEmsgTrackOutput: TrackOutput?,
                    playerId: PlayerId?,
                ): ChunkExtractor? {
                    val validFormat = checkNotNull(representationFormat)!!
                    val containerMimeType = validFormat.containerMimeType
                    val extractor: Extractor =
                        if (MimeTypes.isText(containerMimeType)) {
                            return null
                        } else if (MimeTypes.isMatroska(containerMimeType)) {
                            MatroskaExtractor(MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES)
                        } else {
                            var flags = 0
                            if (enableEventMessageTrack) {
                                flags = flags or FragmentedMp4Extractor.FLAG_ENABLE_EMSG_TRACK
                            }
                            @Suppress("UNCHECKED_CAST")
                            FragmentedMp4Extractor(
                                flags,
                                /* timestampAdjuster= */ null,
                                /* sideloadedTrack= */ null,
                                (closedCaptionFormats as List<Format>?) ?: emptyList(),
                                playerEmsgTrackOutput,
                            )
                        }
                    return BundledChunkExtractor(extractor, primaryTrackType, validFormat)
                }
            }

        private val POSITION_HOLDER: PositionHolder = PositionHolder()
    }
}
