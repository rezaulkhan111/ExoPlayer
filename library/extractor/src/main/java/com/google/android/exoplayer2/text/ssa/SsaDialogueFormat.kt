/*
 * Copyright (C) 2019 The Android Open Source Project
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
package com.google.android.exoplayer2.text.ssa

import android.text.TextUtils
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.common.base.Ascii

/**
 * Represents a Format: line from the [Events] section.
 */
internal class SsaDialogueFormat private constructor(
    @JvmField val startTimeIndex: Int,
    @JvmField val endTimeIndex: Int,
    @JvmField val styleIndex: Int,
    @JvmField val textIndex: Int,
    @JvmField val length: Int
) {

  companion object {

    /**
     * Parses the format info from a 'Format:' line in the [Events] section.
     */
    @JvmStatic
    fun fromFormatLine(formatLine: String): SsaDialogueFormat? {
      var startTimeIndex = C.INDEX_UNSET
      var endTimeIndex = C.INDEX_UNSET
      var styleIndex = C.INDEX_UNSET
      var textIndex = C.INDEX_UNSET
      checkArgument(formatLine.startsWith(SsaDecoder.FORMAT_LINE_PREFIX))
      val keys = TextUtils.split(formatLine.substring(SsaDecoder.FORMAT_LINE_PREFIX.length), ",")
      for (i in keys.indices) {
        when (Ascii.toLowerCase(keys[i].trim())) {
          "start" -> startTimeIndex = i
          "end" -> endTimeIndex = i
          "style" -> styleIndex = i
          "text" -> textIndex = i
        }
      }
      return if (startTimeIndex != C.INDEX_UNSET &&
          endTimeIndex != C.INDEX_UNSET &&
          textIndex != C.INDEX_UNSET) {
        SsaDialogueFormat(startTimeIndex, endTimeIndex, styleIndex, textIndex, keys.size)
      } else {
        null
      }
    }
  }
}
