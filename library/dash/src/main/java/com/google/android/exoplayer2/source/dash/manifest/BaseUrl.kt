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
package com.google.android.exoplayer2.source.dash.manifest

import com.google.common.base.Objects

/** A base URL, as defined by ISO 23009-1, 2nd edition, 5.6. and ETSI TS 103 285 V1.2.1, 10.8.2.1 */
class BaseUrl @JvmOverloads constructor(
    /** The URL. */
    @JvmField val url: String,
    /** The service location. */
    @JvmField val serviceLocation: String = url,
    /** The priority. */
    @JvmField val priority: Int = PRIORITY_UNSET,
    /** The weight. */
    @JvmField val weight: Int = DEFAULT_WEIGHT
) {

  override fun equals(other: Any?): Boolean {
    if (this === other) {
      return true
    }
    if (other !is BaseUrl) {
      return false
    }
    return priority == other.priority &&
        weight == other.weight &&
        Objects.equal(url, other.url) &&
        Objects.equal(serviceLocation, other.serviceLocation)
  }

  override fun hashCode(): Int {
    return Objects.hashCode(url, serviceLocation, priority, weight)
  }

  companion object {
    /** The default weight. */
    const val DEFAULT_WEIGHT = 1

    /** The default priority. */
    const val DEFAULT_DVB_PRIORITY = 1

    /** Constant representing an unset priority in a manifest that does not declare a DVB profile. */
    const val PRIORITY_UNSET = Int.MIN_VALUE
  }
}
