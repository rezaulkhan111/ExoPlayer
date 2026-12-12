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
package com.google.android.exoplayer2.metadata.flac

import android.os.Parcel
import android.os.Parcelable
import com.google.android.exoplayer2.MediaMetadata
import com.google.android.exoplayer2.metadata.Metadata

@Deprecated("Use com.google.android.exoplayer2.metadata.vorbis.VorbisComment instead.")
open class VorbisComment : Metadata.Entry {

  /** The key. */
  @JvmField val key: String

  /** The value. */
  @JvmField val value: String

  constructor(key: String, value: String) {
    this.key = key
    this.value = value
  }

  protected constructor(`in`: Parcel) {
    this.key = checkNotNull(`in`.readString())
    this.value = checkNotNull(`in`.readString())
  }

  override fun populateMediaMetadata(builder: MediaMetadata.Builder?) {
    if (builder == null) return
    when (key) {
      "TITLE" -> builder.setTitle(value)
      "ARTIST" -> builder.setArtist(value)
      "ALBUM" -> builder.setAlbumTitle(value)
      "ALBUMARTIST" -> builder.setAlbumArtist(value)
      "DESCRIPTION" -> builder.setDescription(value)
    }
  }

  override fun toString(): String {
    return "VC: $key=$value"
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) {
      return true
    }
    if (other == null || javaClass != other.javaClass) {
      return false
    }
    val otherComment = other as VorbisComment
    return key == otherComment.key && value == otherComment.value
  }

  override fun hashCode(): Int {
    var result = 17
    result = 31 * result + key.hashCode()
    result = 31 * result + value.hashCode()
    return result
  }

  override fun writeToParcel(dest: Parcel, flags: Int) {
    dest.writeString(key)
    dest.writeString(value)
  }

  override fun describeContents(): Int {
    return 0
  }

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
