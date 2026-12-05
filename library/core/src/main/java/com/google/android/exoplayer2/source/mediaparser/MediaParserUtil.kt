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

import android.media.MediaFormat
import android.media.MediaParser
import android.media.metrics.LogSessionId
import androidx.annotation.DoNotInline
import androidx.annotation.RequiresApi
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.analytics.PlayerId

/**
 * Miscellaneous constants and utility methods related to the [MediaParser] integration.
 *
 * <p>For documentation on constants, please see the [MediaParser] documentation.
 */
object MediaParserUtil {

    const val PARAMETER_IN_BAND_CRYPTO_INFO: String = "android.media.mediaparser.inBandCryptoInfo"
    const val PARAMETER_INCLUDE_SUPPLEMENTAL_DATA: String = "android.media.mediaparser.includeSupplementalData"
    const val PARAMETER_EAGERLY_EXPOSE_TRACK_TYPE: String = "android.media.mediaparser.eagerlyExposeTrackType"
    const val PARAMETER_EXPOSE_DUMMY_SEEK_MAP: String = "android.media.mediaparser.exposeDummySeekMap"
    const val PARAMETER_EXPOSE_CHUNK_INDEX_AS_MEDIA_FORMAT: String = "android.media.mediaParser.exposeChunkIndexAsMediaFormat"
    const val PARAMETER_OVERRIDE_IN_BAND_CAPTION_DECLARATIONS: String = "android.media.mediaParser.overrideInBandCaptionDeclarations"
    const val PARAMETER_EXPOSE_CAPTION_FORMATS: String = "android.media.mediaParser.exposeCaptionFormats"
    const val PARAMETER_IGNORE_TIMESTAMP_OFFSET: String = "android.media.mediaparser.ignoreTimestampOffset"

    /**
     * Returns a [MediaFormat] with equivalent [MediaFormat.KEY_MIME] and [MediaFormat.KEY_CAPTION_SERVICE_NUMBER] to the given [Format].
     */
    @JvmStatic
    @android.annotation.SuppressLint("InlinedApi")
    fun toCaptionsMediaFormat(format: Format): MediaFormat {
        val mediaFormat = MediaFormat()
        mediaFormat.setString(MediaFormat.KEY_MIME, format.sampleMimeType)
        if (format.accessibilityChannel != Format.NO_VALUE) {
            mediaFormat.setInteger(MediaFormat.KEY_CAPTION_SERVICE_NUMBER, format.accessibilityChannel)
        }
        return mediaFormat
    }

    /**
     * Calls [MediaParser.setLogSessionId].
     *
     * @param mediaParser The [MediaParser] to call the method on.
     * @param playerId The [PlayerId] to obtain the [LogSessionId] from.
     */
    @JvmStatic
    @RequiresApi(31)
    fun setLogSessionIdOnMediaParser(mediaParser: MediaParser, playerId: PlayerId) {
        Api31.setLogSessionIdOnMediaParser(mediaParser, playerId)
    }

    @RequiresApi(31)
    private object Api31 {
        @JvmStatic
        @DoNotInline
        fun setLogSessionIdOnMediaParser(mediaParser: MediaParser, playerId: PlayerId) {
            val logSessionId = playerId.getLogSessionId()
            if (logSessionId != LogSessionId.LOG_SESSION_ID_NONE) {
                mediaParser.setLogSessionId(logSessionId)
            }
        }
    }
}
