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
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.common.collect.ImmutableList

/** Decodes data encoded by [CueEncoder]. */
class CueDecoder {

  /**
   * Decodes byte array into list of [Cue] objects.
   *
   * @param bytes byte array produced by [CueEncoder]
   * @return decoded list of [Cue] objects.
   */
  @Suppress("UNCHECKED_CAST", "DEPRECATION")
  fun decode(bytes: ByteArray): ImmutableList<Cue> {
    val parcel = Parcel.obtain()
    parcel.unmarshall(bytes, 0, bytes.size)
    parcel.setDataPosition(0)
    val bundle = parcel.readBundle(Bundle::class.java.classLoader)
    parcel.recycle()
    val bundledCues: ArrayList<Bundle> =
        checkNotNull(bundle!!.getParcelableArrayList(BUNDLED_CUES))!!
    val builder = ImmutableList.builder<Cue>()
    for (i in bundledCues.indices) {
      builder.add(Cue.CREATOR.fromBundle(bundledCues[i]))
    }
    return builder.build()
  }

  companion object {
    // key under which list of cues is saved in the bundle
    internal const val BUNDLED_CUES = "c"
  }
}
