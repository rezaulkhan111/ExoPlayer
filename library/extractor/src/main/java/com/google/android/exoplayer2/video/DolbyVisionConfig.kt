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
package com.google.android.exoplayer2.video

import com.google.android.exoplayer2.util.ParsableByteArray

/** Dolby Vision configuration data. */
class DolbyVisionConfig private constructor(
    /** The profile number. */
    @JvmField val profile: Int,
    /** The level number. */
    @JvmField val level: Int,
    /** The RFC 6381 codecs string. */
    @JvmField val codecs: String
) {

  companion object {

    /**
     * Parses Dolby Vision configuration data.
     *
     * @param data A [ParsableByteArray], whose position is set to the start of the Dolby Vision configuration data to parse.
     * @return The [DolbyVisionConfig] corresponding to the configuration, or `null` if the configuration isn't supported.
     */
    @JvmStatic
    fun parse(data: ParsableByteArray): DolbyVisionConfig? {
      data.skipBytes(2)
      val profileData = data.readUnsignedByte()
      val dvProfile = profileData shr 1
      val dvLevel = ((profileData and 0x1) shl 5) or ((data.readUnsignedByte() shr 3) and 0x1F)
      val codecsPrefix = when (dvProfile) {
        4, 5, 7 -> "dvhe"
        8 -> "hev1"
        9 -> "avc3"
        else -> return null
      }
      val codecs = codecsPrefix + ".0" + dvProfile + (if (dvLevel < 10) ".0" else ".") + dvLevel
      return DolbyVisionConfig(dvProfile, dvLevel, codecs)
    }
  }
}
