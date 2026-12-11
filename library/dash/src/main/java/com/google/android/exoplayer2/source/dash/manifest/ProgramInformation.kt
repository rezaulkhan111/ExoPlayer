/*
 * Copyright (C) 2018 The Android Open Source Project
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
package com.google.android.exoplayer2.source.dash.manifest

import com.google.android.exoplayer2.util.Util

/** A parsed program information element. */
class ProgramInformation(
    /** The title for the media presentation. */
    @JvmField val title: String?,
    /** Information about the original source of the media presentation. */
    @JvmField val source: String?,
    /** A copyright statement for the media presentation. */
    @JvmField val copyright: String?,
    /** A URL that provides more information about the media presentation. */
    @JvmField val moreInformationURL: String?,
    /** Declares the language code(s) for this ProgramInformation. */
    @JvmField val lang: String?
) {

  override fun equals(other: Any?): Boolean {
    if (this === other) {
      return true
    }
    if (other !is ProgramInformation) {
      return false
    }
    return Util.areEqual(title, other.title) &&
        Util.areEqual(source, other.source) &&
        Util.areEqual(copyright, other.copyright) &&
        Util.areEqual(moreInformationURL, other.moreInformationURL) &&
        Util.areEqual(lang, other.lang)
  }

  override fun hashCode(): Int {
    var result = 17
    result = 31 * result + (title?.hashCode() ?: 0)
    result = 31 * result + (source?.hashCode() ?: 0)
    result = 31 * result + (copyright?.hashCode() ?: 0)
    result = 31 * result + (moreInformationURL?.hashCode() ?: 0)
    result = 31 * result + (lang?.hashCode() ?: 0)
    return result
  }
}
