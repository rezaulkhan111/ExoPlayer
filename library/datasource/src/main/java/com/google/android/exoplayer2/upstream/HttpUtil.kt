/*
 * Copyright 2021 The Android Open Source Project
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
package com.google.android.exoplayer2.upstream

import android.text.TextUtils
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Log
import java.util.regex.Pattern
import kotlin.math.max

/** Utility methods for HTTP. */
class HttpUtil private constructor() {

  companion object {

    private const val TAG = "HttpUtil"
    private val CONTENT_RANGE_WITH_START_AND_END: Pattern =
        Pattern.compile("bytes (\\d+)-(\\d+)/(?:\\d+|\\*)")
    private val CONTENT_RANGE_WITH_SIZE: Pattern =
        Pattern.compile("bytes (?:(?:\\d+-\\d+)|\\*)/(\\d+)")

    /**
     * Builds a Range header for the given position and length.
     *
     * @param position The request position.
     * @param length The request length, or [C.LENGTH_UNSET] if the request is unbounded.
     * @return The corresponding range header, or `null` if a header is unnecessary because the
     *     whole resource is being requested.
     */
    @JvmStatic
    fun buildRangeRequestHeader(position: Long, length: Long): String? {
      if (position == 0L && length == C.LENGTH_UNSET.toLong()) {
        return null
      }
      val rangeValue = StringBuilder()
      rangeValue.append("bytes=")
      rangeValue.append(position)
      rangeValue.append("-")
      if (length != C.LENGTH_UNSET.toLong()) {
        rangeValue.append(position + length - 1)
      }
      return rangeValue.toString()
    }

    /**
     * Attempts to parse the document size from a Content-Range header.
     *
     * @param contentRangeHeader The Content-Range header, or `null` if not set.
     * @return The document size, or [C.LENGTH_UNSET] if it could not be determined.
     */
    @JvmStatic
    fun getDocumentSize(contentRangeHeader: String?): Long {
      if (TextUtils.isEmpty(contentRangeHeader)) {
        return C.LENGTH_UNSET.toLong()
      }
      val matcher = CONTENT_RANGE_WITH_SIZE.matcher(contentRangeHeader!!)
      return if (matcher.matches()) checkNotNull(matcher.group(1))!!.toLong() else C.LENGTH_UNSET.toLong()
    }

    /**
     * Attempts to parse the length of a response body from the corresponding response headers.
     *
     * @param contentLengthHeader The Content-Length header, or `null` if not set.
     * @param contentRangeHeader The Content-Range header, or `null` if not set.
     * @return The length of the response body, or [C.LENGTH_UNSET] if it could not be determined.
     */
    @JvmStatic
    fun getContentLength(contentLengthHeader: String?, contentRangeHeader: String?): Long {
      var contentLength: Long = C.LENGTH_UNSET.toLong()
      if (!TextUtils.isEmpty(contentLengthHeader)) {
        try {
          contentLength = contentLengthHeader!!.toLong()
        } catch (e: NumberFormatException) {
          Log.e(TAG, "Unexpected Content-Length [$contentLengthHeader]")
        }
      }
      if (!TextUtils.isEmpty(contentRangeHeader)) {
        val matcher = CONTENT_RANGE_WITH_START_AND_END.matcher(contentRangeHeader!!)
        if (matcher.matches()) {
          try {
            val contentLengthFromRange =
                checkNotNull(matcher.group(2))!!.toLong() - checkNotNull(matcher.group(1))!!.toLong() + 1
            if (contentLength < 0) {
              contentLength = contentLengthFromRange
            } else if (contentLength != contentLengthFromRange) {
              Log.w(TAG, "Inconsistent headers [$contentLengthHeader] [$contentRangeHeader]")
              contentLength = max(contentLength, contentLengthFromRange)
            }
          } catch (e: NumberFormatException) {
            Log.e(TAG, "Unexpected Content-Range [$contentRangeHeader]")
          }
        }
      }
      return contentLength
    }
  }
}
