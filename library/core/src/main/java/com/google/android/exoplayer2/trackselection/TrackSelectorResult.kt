/*
 * Copyright (C) 2017 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.android.exoplayer2.trackselection

import com.google.android.exoplayer2.RendererConfiguration
import com.google.android.exoplayer2.Tracks
import com.google.android.exoplayer2.util.Util

/** The result of a [TrackSelector] operation. */
class TrackSelectorResult(
    /**
     * A [RendererConfiguration] for each renderer. A null entry indicates the corresponding
     * renderer should be disabled.
     */
    @JvmField val rendererConfigurations: Array<RendererConfiguration?>,
    selections: Array<ExoTrackSelection?>,
    /** Describe the tracks and which one were selected. */
    @JvmField val tracks: Tracks,
    /**
     * An opaque object that will be returned to [TrackSelector.onSelectionActivated]
     * should the selections be activated.
     */
    @JvmField val info: Any?,
) {
    /** The number of selections in the result. Greater than or equal to zero. */
    @JvmField val length: Int = rendererConfigurations.size

    /** A [ExoTrackSelection] array containing the track selection for each renderer. */
    @JvmField val selections: Array<ExoTrackSelection?> = selections.clone()

    /**
     * @param rendererConfigurations A [RendererConfiguration] for each renderer. A null entry
     *     indicates the corresponding renderer should be disabled.
     * @param selections A [ExoTrackSelection] array containing the selection for each renderer.
     * @param info An opaque object that will be returned to [TrackSelector.onSelectionActivated]
     *     should the selection be activated. May be `null`.
     * @deprecated Use [TrackSelectorResult].
     */
    @Deprecated("Use TrackSelectorResult(Array<RendererConfiguration?>, Array<ExoTrackSelection?>, Tracks, Any?)")
    constructor(
        rendererConfigurations: Array<RendererConfiguration?>,
        selections: Array<ExoTrackSelection?>,
        info: Any?,
    ) : this(rendererConfigurations, selections, Tracks.EMPTY, info)

    /** Returns whether the renderer at the specified index is enabled. */
    fun isRendererEnabled(index: Int): Boolean {
        return rendererConfigurations[index] != null
    }

    /**
     * Returns whether this result is equivalent to `other` for all renderers.
     *
     * @param other The other [TrackSelectorResult]. May be null, in which case `false`
     *     will be returned.
     * @return Whether this result is equivalent to `other` for all renderers.
     */
    fun isEquivalent(other: TrackSelectorResult?): Boolean {
        if ((other == null) || (other.selections.size != selections.size)) {
            return false
        }
        for (i in selections.indices) {
            if (!isEquivalent(other, i)) {
                return false
            }
        }
        return true
    }

    /**
     * Returns whether this result is equivalent to `other` for the renderer at the given index.
     * The results are equivalent if they have equal track selections and configurations for the
     * renderer.
     *
     * @param other The other [TrackSelectorResult]. May be null, in which case `false`
     *     will be returned.
     * @param index The renderer index to check for equivalence.
     * @return Whether this result is equivalent to `other` for the renderer at the specified
     *     index.
     */
    fun isEquivalent(other: TrackSelectorResult?, index: Int): Boolean {
        if (other == null) {
            return false
        }
        return Util.areEqual(rendererConfigurations[index], other.rendererConfigurations[index]) &&
            Util.areEqual(selections[index], other.selections[index])
    }
}
