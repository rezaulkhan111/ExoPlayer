/*
 * Copyright (C) 2016 The Android Open Source Project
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

import com.google.android.exoplayer2.C.TrackType
import java.util.Collections

/** Represents a set of interchangeable encoded versions of a media content component. */
open class AdaptationSet(
    /**
     * A non-negative identifier for the adaptation set that's unique in the scope of its containing
     * period, or [ID_UNSET] if not specified.
     */
    @JvmField val id: Int,
    /** The [TrackType] of the adaptation set. */
    @JvmField @TrackType val type: Int,
    representations: List<Representation>,
    accessibilityDescriptors: List<Descriptor>,
    essentialProperties: List<Descriptor>,
    supplementalProperties: List<Descriptor>
) {

  /** [Representation]s in the adaptation set. */
  @JvmField val representations: List<Representation> = Collections.unmodifiableList(representations)

  /** Accessibility descriptors in the adaptation set. */
  @JvmField val accessibilityDescriptors: List<Descriptor> = Collections.unmodifiableList(accessibilityDescriptors)

  /** Essential properties in the adaptation set. */
  @JvmField val essentialProperties: List<Descriptor> = Collections.unmodifiableList(essentialProperties)

  /** Supplemental properties in the adaptation set. */
  @JvmField val supplementalProperties: List<Descriptor> = Collections.unmodifiableList(supplementalProperties)

  companion object {
    /** Value of [id] indicating no value is set. */
    const val ID_UNSET = -1
  }
}
