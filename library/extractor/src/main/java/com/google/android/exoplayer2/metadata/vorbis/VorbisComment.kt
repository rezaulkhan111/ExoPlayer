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
package com.google.android.exoplayer2.metadata.vorbis

import android.os.Parcel
import android.os.Parcelable

/** A vorbis comment, extracted from a FLAC or Ogg file. */
@Suppress("DEPRECATION")
class VorbisComment : com.google.android.exoplayer2.metadata.flac.VorbisComment {

  constructor(key: String, value: String) : super(key, value)

  internal constructor(`in`: Parcel) : super(`in`)

  companion object {
    @JvmField
    val CREATOR: Parcelable.Creator<VorbisComment> =
        object : Parcelable.Creator<VorbisComment> {
          override fun createFromParcel(`in`: Parcel): VorbisComment {
            return VorbisComment(`in`)
          }

          override fun newArray(size: Int): Array<VorbisComment?> {
            return arrayOfNulls(size)
          }
        }
  }
}
