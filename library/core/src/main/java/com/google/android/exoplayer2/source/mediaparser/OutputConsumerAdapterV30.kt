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
package com.google.android.exoplayer2.source.mediaparser

import android.annotation.SuppressLint
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaParser
import android.util.Pair
import androidx.annotation.RequiresApi
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.drm.DrmInitData
import com.google.android.exoplayer2.drm.DrmInitData.SchemeData
import com.google.android.exoplayer2.extractor.ChunkIndex
import com.google.android.exoplayer2.extractor.DummyExtractorOutput
import com.google.android.exoplayer2.extractor.ExtractorOutput
import com.google.android.exoplayer2.extractor.SeekMap
import com.google.android.exoplayer2.extractor.SeekPoint
import com.google.android.exoplayer2.extractor.TrackOutput
import com.google.android.exoplayer2.extractor.TrackOutput.CryptoData
import com.google.android.exoplayer2.upstream.DataReader
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.MediaFormatUtil
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.TimestampAdjuster
import com.google.android.exoplayer2.util.Util
import com.google.common.collect.ImmutableList
import java.io.IOException
import java.util.ArrayList
import java.util.regex.Pattern

/**
 * [MediaParser.OutputConsumer] implementation that redirects output to an [ExtractorOutput].
 */
@RequiresApi(30)
@SuppressLint("Override") // TODO: Remove once the SDK becomes stable.
class OutputConsumerAdapterV30 @JvmOverloads constructor(
    private val primaryTrackManifestFormat: Format? = null,
    @C.TrackType private val primaryTrackType: Int = C.TRACK_TYPE_NONE,
    private val expectDummySeekMap: Boolean = false,
) : MediaParser.OutputConsumer {

    private val trackOutputs: ArrayList<TrackOutput?> = ArrayList()
    private val trackFormats: ArrayList<Format?> = ArrayList()
    private val lastReceivedCryptoInfos: ArrayList<MediaCodec.CryptoInfo?> = ArrayList()
    private val lastOutputCryptoDatas: ArrayList<CryptoData?> = ArrayList()
    private val scratchDataReaderAdapter: DataReaderAdapter = DataReaderAdapter()

    private var extractorOutput: ExtractorOutput = DummyExtractorOutput()
    var dummySeekMap: MediaParser.SeekMap? = null
        private set
    private var lastSeekMap: MediaParser.SeekMap? = null
    private var containerMimeType: String? = null
    var chunkIndex: ChunkIndex? = null
        private set
    private var timestampAdjuster: TimestampAdjuster? = null
    private var muxedCaptionFormats: List<Format> = ImmutableList.of()
    private var primaryTrackIndex: Int = 0
    private var sampleTimestampUpperLimitFilterUs: Long = C.TIME_UNSET
    private var tracksFoundCalled: Boolean = false
    private var tracksEnded: Boolean = false
    private var seekingDisabled: Boolean = false

    /**
     * Sets an upper limit for sample timestamp filtering.
     *
     * <p>When set, samples with timestamps greater than `sampleTimestampUpperLimitFilterUs`
     * will be discarded.
     *
     * @param sampleTimestampUpperLimitFilterUs The maximum allowed sample timestamp, or
     * [C.TIME_UNSET] to remove filtering.
     */
    fun setSampleTimestampUpperLimitFilterUs(sampleTimestampUpperLimitFilterUs: Long) {
        this.sampleTimestampUpperLimitFilterUs = sampleTimestampUpperLimitFilterUs
    }

    /** Sets a [TimestampAdjuster] for adjusting the timestamps of the output samples. */
    fun setTimestampAdjuster(timestampAdjuster: TimestampAdjuster) {
        this.timestampAdjuster = timestampAdjuster
    }

    /** Sets the [ExtractorOutput] to which [MediaParser]'s output is directed. */
    fun setExtractorOutput(extractorOutput: ExtractorOutput) {
        this.extractorOutput = extractorOutput
    }

    /** Sets [Format] information associated to the caption tracks multiplexed in the media. */
    fun setMuxedCaptionFormats(muxedCaptionFormats: List<Format>) {
        this.muxedCaptionFormats = muxedCaptionFormats
    }

    /** Overrides future received [SeekMap]s with non-seekable instances. */
    fun disableSeeking() {
        seekingDisabled = true
    }

    /**
     * Returns the [MediaParser.SeekPoint] instances corresponding to the given timestamp.
     *
     * @param seekTimeUs The timestamp in microseconds to retrieve [MediaParser.SeekPoint]
     * instances for.
     * @return The [MediaParser.SeekPoint] instances corresponding to the given timestamp.
     */
    fun getSeekPoints(seekTimeUs: Long): Pair<MediaParser.SeekPoint, MediaParser.SeekPoint> {
        return lastSeekMap?.getSeekPoints(seekTimeUs) ?: SEEK_POINT_PAIR_START
    }

    /**
     * Defines the container mime type to propagate through [TrackOutput.format].
     *
     * @param parserName The name of the selected parser.
     */
    fun setSelectedParserName(parserName: String) {
        containerMimeType = getMimeType(parserName)
    }

    /**
     * Returns the last output format for each track, or null if not all the tracks have been
     * identified.
     */
    fun getSampleFormats(): Array<Format>? {
        if (!tracksFoundCalled) {
            return null
        }
        val sampleFormats = arrayOfNulls<Format>(trackFormats.size)
        for (i in trackFormats.indices) {
            sampleFormats[i] = checkNotNull(trackFormats[i])
        }
        @Suppress("UNCHECKED_CAST")
        return sampleFormats as Array<Format>
    }

    // MediaParser.OutputConsumer implementation.

    override fun onTrackCountFound(numberOfTracks: Int) {
        tracksFoundCalled = true
        maybeEndTracks()
    }

    override fun onSeekMapFound(seekMap: MediaParser.SeekMap) {
        if (expectDummySeekMap && dummySeekMap == null) {
            dummySeekMap = seekMap
        } else {
            lastSeekMap = seekMap
            val durationUs = seekMap.durationMicros
            extractorOutput.seekMap(
                if (seekingDisabled) {
                    SeekMap.Unseekable(
                        if (durationUs != MediaParser.SeekMap.UNKNOWN_DURATION.toLong()) durationUs else C.TIME_UNSET,
                    )
                } else {
                    SeekMapAdapter(seekMap)
                },
            )
        }
    }

    override fun onTrackDataFound(trackIndex: Int, trackData: MediaParser.TrackData) {
        if (maybeObtainChunkIndex(trackData.mediaFormat)) {
            return
        }

        ensureSpaceForTrackIndex(trackIndex)
        var trackOutput = trackOutputs[trackIndex]
        if (trackOutput == null) {
            val trackTypeString = trackData.mediaFormat.getString(MEDIA_FORMAT_KEY_TRACK_TYPE)
            val trackType =
                toTrackTypeConstant(
                    trackTypeString ?: trackData.mediaFormat.getString(MediaFormat.KEY_MIME),
                )
            if (trackType == primaryTrackType) {
                primaryTrackIndex = trackIndex
            }
            trackOutput = extractorOutput.track(trackIndex, trackType)
            trackOutputs[trackIndex] = trackOutput
            if (trackTypeString != null) {
                return
            }
        }
        val format = toExoPlayerFormat(trackData)
        val outputFormat = if (primaryTrackManifestFormat != null && trackIndex == primaryTrackIndex) {
            format.withManifestFormatInfo(primaryTrackManifestFormat)
        } else {
            format
        }
        trackOutput!!.format(outputFormat)
        trackFormats[trackIndex] = format
        maybeEndTracks()
    }

    @Throws(IOException::class)
    override fun onSampleDataFound(trackIndex: Int, sampleData: MediaParser.InputReader) {
        ensureSpaceForTrackIndex(trackIndex)
        scratchDataReaderAdapter.input = sampleData
        var trackOutput = trackOutputs[trackIndex]
        if (trackOutput == null) {
            trackOutput = extractorOutput.track(trackIndex, C.TRACK_TYPE_UNKNOWN)
            trackOutputs[trackIndex] = trackOutput
        }
        trackOutput!!.sampleData(
            scratchDataReaderAdapter, sampleData.length.toInt(), /* allowEndOfInput= */ true,
        )
    }

    override fun onSampleCompleted(
        trackIndex: Int,
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoInfo: MediaCodec.CryptoInfo?,
    ) {
        var sampleTimeUs = timeUs
        if (sampleTimestampUpperLimitFilterUs != C.TIME_UNSET && sampleTimeUs >= sampleTimestampUpperLimitFilterUs) {
            return
        } else if (timestampAdjuster != null) {
            sampleTimeUs = timestampAdjuster!!.adjustSampleTimestamp(sampleTimeUs)
        }
        checkNotNull(trackOutputs[trackIndex])!!
            .sampleMetadata(sampleTimeUs, flags, size, offset, toExoPlayerCryptoData(trackIndex, cryptoInfo))
    }

    private fun maybeObtainChunkIndex(mediaFormat: MediaFormat): Boolean {
        val chunkIndexSizesByteBuffer = mediaFormat.getByteBuffer(MEDIA_FORMAT_KEY_CHUNK_INDEX_SIZES)
            ?: return false
        val chunkIndexSizes = chunkIndexSizesByteBuffer.asIntBuffer()
        val chunkIndexOffsets = checkNotNull(mediaFormat.getByteBuffer(MEDIA_FORMAT_KEY_CHUNK_INDEX_OFFSETS))!!.asLongBuffer()
        val chunkIndexDurationsUs = checkNotNull(mediaFormat.getByteBuffer(MEDIA_FORMAT_KEY_CHUNK_INDEX_DURATIONS))!!.asLongBuffer()
        val chunkIndexTimesUs = checkNotNull(mediaFormat.getByteBuffer(MEDIA_FORMAT_KEY_CHUNK_INDEX_TIMES))!!.asLongBuffer()
        val sizes = IntArray(chunkIndexSizes.remaining())
        val offsets = LongArray(chunkIndexOffsets.remaining())
        val durationsUs = LongArray(chunkIndexDurationsUs.remaining())
        val timesUs = LongArray(chunkIndexTimesUs.remaining())
        chunkIndexSizes.get(sizes)
        chunkIndexOffsets.get(offsets)
        chunkIndexDurationsUs.get(durationsUs)
        chunkIndexTimesUs.get(timesUs)
        val index = ChunkIndex(sizes, offsets, durationsUs, timesUs)
        chunkIndex = index
        extractorOutput.seekMap(index)
        return true
    }

    private fun ensureSpaceForTrackIndex(trackIndex: Int) {
        for (i in trackOutputs.size..trackIndex) {
            trackOutputs.add(null)
            trackFormats.add(null)
            lastReceivedCryptoInfos.add(null)
            lastOutputCryptoDatas.add(null)
        }
    }

    private fun toExoPlayerCryptoData(trackIndex: Int, cryptoInfo: MediaCodec.CryptoInfo?): CryptoData? {
        if (cryptoInfo == null) {
            return null
        }

        val lastReceivedCryptoInfo = lastReceivedCryptoInfos[trackIndex]
        val cryptoDataToOutput: CryptoData
        if (lastReceivedCryptoInfo === cryptoInfo) {
            cryptoDataToOutput = checkNotNull(lastOutputCryptoDatas[trackIndex])!!
        } else {
            var encryptedBlocks: Int
            var clearBlocks: Int
            try {
                val matcher = REGEX_CRYPTO_INFO_PATTERN.matcher(cryptoInfo.toString())
                matcher.find()
                encryptedBlocks = matcher.group(1)!!.toInt()
                clearBlocks = matcher.group(2)!!.toInt()
            } catch (e: RuntimeException) {
                Log.e(TAG, "Unexpected error while parsing CryptoInfo: $cryptoInfo", e)
                encryptedBlocks = 0
                clearBlocks = 0
            }
            cryptoDataToOutput = CryptoData(cryptoInfo.mode, cryptoInfo.key, encryptedBlocks, clearBlocks)
            lastReceivedCryptoInfos[trackIndex] = cryptoInfo
            lastOutputCryptoDatas[trackIndex] = cryptoDataToOutput
        }
        return cryptoDataToOutput
    }

    private fun maybeEndTracks() {
        if (!tracksFoundCalled || tracksEnded) {
            return
        }
        val size = trackOutputs.size
        for (i in 0 until size) {
            if (trackOutputs[i] == null) {
                return
            }
        }
        extractorOutput.endTracks()
        tracksEnded = true
    }

    private fun toExoPlayerFormat(trackData: MediaParser.TrackData): Format {
        val mediaFormat = trackData.mediaFormat
        val mediaFormatMimeType = mediaFormat.getString(MediaFormat.KEY_MIME)
        val mediaFormatAccessibilityChannel =
            mediaFormat.getInteger(
                MediaFormat.KEY_CAPTION_SERVICE_NUMBER, /* defaultValue= */ Format.NO_VALUE,
            )
        val formatBuilder =
            Format.Builder()
                .setDrmInitData(
                    toExoPlayerDrmInitData(
                        mediaFormat.getString("crypto-mode-fourcc"), trackData.drmInitData,
                    ),
                )
                .setContainerMimeType(containerMimeType)
                .setPeakBitrate(
                    mediaFormat.getInteger(
                        MediaFormat.KEY_BIT_RATE, /* defaultValue= */ Format.NO_VALUE,
                    ),
                )
                .setChannelCount(
                    mediaFormat.getInteger(
                        MediaFormat.KEY_CHANNEL_COUNT, /* defaultValue= */ Format.NO_VALUE,
                    ),
                )
                .setColorInfo(MediaFormatUtil.getColorInfo(mediaFormat))
                .setSampleMimeType(mediaFormatMimeType)
                .setCodecs(mediaFormat.getString(MediaFormat.KEY_CODECS_STRING))
                .setFrameRate(
                    mediaFormat.getFloat(
                        MediaFormat.KEY_FRAME_RATE, /* defaultValue= */ Format.NO_VALUE.toFloat(),
                    ),
                )
                .setWidth(
                    mediaFormat.getInteger(MediaFormat.KEY_WIDTH, /* defaultValue= */ Format.NO_VALUE),
                )
                .setHeight(
                    mediaFormat.getInteger(MediaFormat.KEY_HEIGHT, /* defaultValue= */ Format.NO_VALUE),
                )
                .setInitializationData(getInitializationData(mediaFormat))
                .setLanguage(mediaFormat.getString(MediaFormat.KEY_LANGUAGE))
                .setMaxInputSize(
                    mediaFormat.getInteger(
                        MediaFormat.KEY_MAX_INPUT_SIZE, /* defaultValue= */ Format.NO_VALUE,
                    ),
                )
                .setPcmEncoding(
                    mediaFormat.getInteger("exo-pcm-encoding", /* defaultValue= */ Format.NO_VALUE),
                )
                .setRotationDegrees(
                    mediaFormat.getInteger(MediaFormat.KEY_ROTATION, /* defaultValue= */ 0),
                )
                .setSampleRate(
                    mediaFormat.getInteger(
                        MediaFormat.KEY_SAMPLE_RATE, /* defaultValue= */ Format.NO_VALUE,
                    ),
                )
                .setSelectionFlags(getSelectionFlags(mediaFormat))
                .setEncoderDelay(
                    mediaFormat.getInteger(MediaFormat.KEY_ENCODER_DELAY, /* defaultValue= */ 0),
                )
                .setEncoderPadding(
                    mediaFormat.getInteger(MediaFormat.KEY_ENCODER_PADDING, /* defaultValue= */ 0),
                )
                .setPixelWidthHeightRatio(
                    mediaFormat.getFloat("pixel-width-height-ratio-float", /* defaultValue= */ 1f),
                )
                .setSubsampleOffsetUs(
                    mediaFormat.getLong(
                        "subsample-offset-us-long", /* defaultValue= */ Format.OFFSET_SAMPLE_RELATIVE,
                    ),
                )
                .setAccessibilityChannel(mediaFormatAccessibilityChannel)
        for (i in muxedCaptionFormats.indices) {
            val muxedCaptionFormat = muxedCaptionFormats[i]
            if (Util.areEqual(muxedCaptionFormat.sampleMimeType, mediaFormatMimeType) &&
                muxedCaptionFormat.accessibilityChannel == mediaFormatAccessibilityChannel
            ) {
                formatBuilder
                    .setLanguage(muxedCaptionFormat.language)
                    .setRoleFlags(muxedCaptionFormat.roleFlags)
                    .setSelectionFlags(muxedCaptionFormat.selectionFlags)
                    .setLabel(muxedCaptionFormat.label)
                    .setMetadata(muxedCaptionFormat.metadata)
                break
            }
        }
        return formatBuilder.build()
    }

    private class SeekMapAdapter(private val adaptedSeekMap: MediaParser.SeekMap) : SeekMap {

        override fun isSeekable(): Boolean {
            return adaptedSeekMap.isSeekable
        }

        override fun getDurationUs(): Long {
            val durationMicros = adaptedSeekMap.durationMicros
            return if (durationMicros != MediaParser.SeekMap.UNKNOWN_DURATION.toLong()) durationMicros else C.TIME_UNSET
        }

        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            val seekPoints = adaptedSeekMap.getSeekPoints(timeUs)
            return if (seekPoints.first == seekPoints.second) {
                SeekMap.SeekPoints(asExoPlayerSeekPoint(seekPoints.first))
            } else {
                SeekMap.SeekPoints(
                    asExoPlayerSeekPoint(seekPoints.first), asExoPlayerSeekPoint(seekPoints.second),
                )
            }
        }

        private fun asExoPlayerSeekPoint(seekPoint: MediaParser.SeekPoint): SeekPoint {
            return SeekPoint(seekPoint.timeMicros, seekPoint.position)
        }
    }

    private class DataReaderAdapter : DataReader {
        @JvmField var input: MediaParser.InputReader? = null

        override fun read(buffer: ByteArray?, offset: Int, length: Int): Int {
            return input!!.read(buffer!!, offset, length)
        }
    }

    companion object {
        private const val TAG = "OConsumerAdapterV30"

        private val SEEK_POINT_PAIR_START: Pair<MediaParser.SeekPoint, MediaParser.SeekPoint> =
            Pair.create(MediaParser.SeekPoint.START, MediaParser.SeekPoint.START)
        private const val MEDIA_FORMAT_KEY_TRACK_TYPE = "track-type-string"
        private const val MEDIA_FORMAT_KEY_CHUNK_INDEX_SIZES = "chunk-index-int-sizes"
        private const val MEDIA_FORMAT_KEY_CHUNK_INDEX_OFFSETS = "chunk-index-long-offsets"
        private const val MEDIA_FORMAT_KEY_CHUNK_INDEX_DURATIONS = "chunk-index-long-us-durations"
        private const val MEDIA_FORMAT_KEY_CHUNK_INDEX_TIMES = "chunk-index-long-us-times"
        private val REGEX_CRYPTO_INFO_PATTERN: Pattern =
            Pattern.compile("pattern \\(encrypt: (\\d+), skip: (\\d+)\\)")

        private fun toTrackTypeConstant(string: String?): @C.TrackType Int {
            if (string == null) {
                return C.TRACK_TYPE_UNKNOWN
            }
            return when (string) {
                "audio" -> C.TRACK_TYPE_AUDIO
                "video" -> C.TRACK_TYPE_VIDEO
                "text" -> C.TRACK_TYPE_TEXT
                "metadata" -> C.TRACK_TYPE_METADATA
                "unknown" -> C.TRACK_TYPE_UNKNOWN
                else -> MimeTypes.getTrackType(string)
            }
        }

        private fun toExoPlayerDrmInitData(
            schemeType: String?,
            drmInitData: android.media.DrmInitData?,
        ): DrmInitData? {
            if (drmInitData == null) {
                return null
            }
            val schemeDatas = arrayOfNulls<SchemeData>(drmInitData.schemeInitDataCount)
            for (i in schemeDatas.indices) {
                val schemeInitData = drmInitData.getSchemeInitDataAt(i)
                schemeDatas[i] =
                    SchemeData(schemeInitData.uuid, schemeInitData.mimeType, schemeInitData.data)
            }
            @Suppress("UNCHECKED_CAST")
            return DrmInitData(schemeType, *(schemeDatas as Array<SchemeData>))
        }

        private fun getSelectionFlags(mediaFormat: MediaFormat): Int {
            var selectionFlags = 0
            selectionFlags = selectionFlags or getFlag(
                mediaFormat,
                /* key= */ MediaFormat.KEY_IS_AUTOSELECT,
                /* returnValueIfPresent= */ C.SELECTION_FLAG_AUTOSELECT,
            )
            selectionFlags = selectionFlags or getFlag(
                mediaFormat,
                /* key= */ MediaFormat.KEY_IS_DEFAULT,
                /* returnValueIfPresent= */ C.SELECTION_FLAG_DEFAULT,
            )
            selectionFlags = selectionFlags or getFlag(
                mediaFormat,
                /* key= */ MediaFormat.KEY_IS_FORCED_SUBTITLE,
                /* returnValueIfPresent= */ C.SELECTION_FLAG_FORCED,
            )
            return selectionFlags
        }

        private fun getFlag(mediaFormat: MediaFormat, key: String, returnValueIfPresent: Int): Int {
            return if (mediaFormat.getInteger(key, /* defaultValue= */ 0) != 0) returnValueIfPresent else 0
        }

        private fun getInitializationData(mediaFormat: MediaFormat): List<ByteArray> {
            val initData = ArrayList<ByteArray>()
            var i = 0
            while (true) {
                val byteBuffer = mediaFormat.getByteBuffer("csd-" + i++) ?: break
                initData.add(MediaFormatUtil.getArray(byteBuffer))
            }
            return initData
        }

        private fun getMimeType(parserName: String): String {
            return when (parserName) {
                MediaParser.PARSER_NAME_MATROSKA -> MimeTypes.VIDEO_WEBM
                MediaParser.PARSER_NAME_FMP4, MediaParser.PARSER_NAME_MP4 -> MimeTypes.VIDEO_MP4
                MediaParser.PARSER_NAME_MP3 -> MimeTypes.AUDIO_MPEG
                MediaParser.PARSER_NAME_ADTS -> MimeTypes.AUDIO_AAC
                MediaParser.PARSER_NAME_AC3 -> MimeTypes.AUDIO_AC3
                MediaParser.PARSER_NAME_TS -> MimeTypes.VIDEO_MP2T
                MediaParser.PARSER_NAME_FLV -> MimeTypes.VIDEO_FLV
                MediaParser.PARSER_NAME_OGG -> MimeTypes.AUDIO_OGG
                MediaParser.PARSER_NAME_PS -> MimeTypes.VIDEO_PS
                MediaParser.PARSER_NAME_WAV -> MimeTypes.AUDIO_RAW
                MediaParser.PARSER_NAME_AMR -> MimeTypes.AUDIO_AMR
                MediaParser.PARSER_NAME_AC4 -> MimeTypes.AUDIO_AC4
                MediaParser.PARSER_NAME_FLAC -> MimeTypes.AUDIO_FLAC
                else -> throw IllegalArgumentException("Illegal parser name: $parserName")
            }
        }
    }
}
