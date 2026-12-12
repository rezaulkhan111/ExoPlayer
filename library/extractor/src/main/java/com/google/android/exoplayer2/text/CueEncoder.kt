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
package com.google.android.exoplayer2.text

import android.os.Bundle
import android.os.Parcel

/** Encodes data that can be decoded by [CueDecoder]. */
class CueEncoder {
  /**
   * Encodes a [List] of [Cue] to a byte array that can be decoded by [CueDecoder].
   *
   * @param cues Cues to be encoded.
   * @return The serialized byte array.
   */
  fun encode(cues: List<Cue>): ByteArray {
    val bundledCues = ArrayList<Bundle>(cues.size)
    for (i in cues.indices) {
      bundledCues.add(cues[i].toBundle())
    }
    val allCuesBundle = Bundle()
    allCuesBundle.putParcelableArrayList(CueDecoder.BUNDLED_CUES, bundledCues)
    val parcel = Parcel.obtain()
    parcel.writeBundle(allCuesBundle)
    val bytes = parcel.marshall()
    parcel.recycle()

    return bytes
  }
}
