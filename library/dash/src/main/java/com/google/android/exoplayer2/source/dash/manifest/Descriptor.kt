/*
 * Copyright (C) 2014 The Android Open Source Project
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

/** A descriptor, as defined by ISO 23009-1, 2nd edition, 5.8.2. */
class Descriptor(
    /** The scheme URI. */
    @JvmField val schemeIdUri: String,
    /** The value, or null. */
    @JvmField val value: String?,
    /** The identifier, or null. */
    @JvmField val id: String?
) {

  override fun equals(other: Any?): Boolean {
    if (this === other) {
      return true
    }
    if (other == null || javaClass != other.javaClass) {
      return false
    }
    val that = other as Descriptor
    return Util.areEqual(schemeIdUri, that.schemeIdUri) &&
        Util.areEqual(value, that.value) &&
        Util.areEqual(id, that.id)
  }

  override fun hashCode(): Int {
    var result = schemeIdUri.hashCode()
    result = 31 * result + (value?.hashCode() ?: 0)
    result = 31 * result + (id?.hashCode() ?: 0)
    return result
  }
}
