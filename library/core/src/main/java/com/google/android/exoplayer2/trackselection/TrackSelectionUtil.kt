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
package com.google.android.exoplayer2.trackselection

import android.os.SystemClock
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.RendererCapabilities
import com.google.android.exoplayer2.Tracks
import com.google.android.exoplayer2.source.TrackGroupArray
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy
import com.google.common.collect.ImmutableList

/** Track selection related utility methods. */
object TrackSelectionUtil {

    /** Functional interface to create a single adaptive track selection. */
    fun interface AdaptiveTrackSelectionFactory {
        /**
         * Creates an adaptive track selection for the provided track selection definition.
         *
         * @param trackSelectionDefinition A [ExoTrackSelection.Definition] for the track selection.
         * @return The created track selection.
         */
        fun createAdaptiveTrackSelection(trackSelectionDefinition: ExoTrackSelection.Definition): ExoTrackSelection
    }

    /**
     * Creates track selections for an array of track selection definitions, with at most one
     * multi-track adaptive selection.
     *
     * @param definitions The list of track selection [ExoTrackSelection.Definition definitions]. May include null
     *     values.
     * @param adaptiveTrackSelectionFactory A factory for the multi-track adaptive track selection.
     * @return The array of created track selection. For null entries in `definitions` returns
     *     null values.
     */
    @JvmStatic
    fun createTrackSelectionsForDefinitions(
        definitions: Array<ExoTrackSelection.Definition?>?,
        adaptiveTrackSelectionFactory: AdaptiveTrackSelectionFactory,
    ): Array<ExoTrackSelection?> {
        if (definitions == null) {
            return emptyArray()
        }
        val selections = arrayOfNulls<ExoTrackSelection>(definitions.size)
        var createdAdaptiveTrackSelection = false
        for (i in definitions.indices) {
            val definition = definitions[i] ?: continue
            val tracks = definition.tracks ?: continue
            if ((tracks.size > 1) && !createdAdaptiveTrackSelection) {
                createdAdaptiveTrackSelection = true
                selections[i] = adaptiveTrackSelectionFactory.createAdaptiveTrackSelection(definition)
            } else {
                selections[i] = FixedTrackSelection(
                    definition.group!!, tracks[0], definition.type,
                )
            }
        }
        return selections
    }

    /**
     * Updates [DefaultTrackSelector.Parameters] with an override.
     *
     * @param parameters The current [DefaultTrackSelector.Parameters] to build upon.
     * @param rendererIndex The renderer index to update.
     * @param trackGroupArray The [TrackGroupArray] of the renderer.
     * @param isDisabled Whether the renderer should be set disabled.
     * @param override An optional override for the renderer. If null, no override will be set and an
     *     existing override for this renderer will be cleared.
     * @return The updated [DefaultTrackSelector.Parameters].
     */
    @JvmStatic
    @Suppress("DEPRECATION")
    fun updateParametersWithOverride(
        parameters: DefaultTrackSelector.Parameters,
        rendererIndex: Int,
        trackGroupArray: TrackGroupArray,
        isDisabled: Boolean,
        override: DefaultTrackSelector.SelectionOverride?,
    ): DefaultTrackSelector.Parameters {
        val builder = parameters
            .buildUpon()
            .clearSelectionOverrides(rendererIndex)
            .setRendererDisabled(rendererIndex, isDisabled)
        if (override != null) {
            builder.setSelectionOverride(rendererIndex, trackGroupArray, override)
        }
        return builder.build()
    }

    /**
     * Returns the [LoadErrorHandlingPolicy.FallbackOptions] with the tracks of the given [ExoTrackSelection]
     * and with a single location option indicating that there are no alternative locations available.
     *
     * @param trackSelection The track selection to get the number of total and excluded tracks.
     * @return The [LoadErrorHandlingPolicy.FallbackOptions] for the given track selection.
     */
    @JvmStatic
    fun createFallbackOptions(
        trackSelection: ExoTrackSelection,
    ): LoadErrorHandlingPolicy.FallbackOptions {
        val nowMs = SystemClock.elapsedRealtime()
        val numberOfTracks = trackSelection.length()
        var numberOfExcludedTracks = 0
        for (i in 0 until numberOfTracks) {
            if (trackSelection.isBlacklisted(i, nowMs)) {
                numberOfExcludedTracks++
            }
        }
        return LoadErrorHandlingPolicy.FallbackOptions(
            /* numberOfLocations= */ 1,
            /* numberOfExcludedLocations= */ 0,
            numberOfTracks,
            numberOfExcludedTracks,
        )
    }

    /**
     * Returns [Tracks] built from [MappingTrackSelector.MappedTrackInfo] and [TrackSelection]s
     * for each renderer.
     *
     * @param mappedTrackInfo The [MappingTrackSelector.MappedTrackInfo]
     * @param selections The track selections, indexed by renderer. A null entry indicates that a
     *     renderer does not have any selected tracks.
     * @return The corresponding [Tracks].
     */
    @JvmStatic
    fun buildTracks(
        mappedTrackInfo: MappingTrackSelector.MappedTrackInfo,
        selections: Array<TrackSelection?>?,
    ): Tracks {
        val listSelections = Array(selections?.size ?: 0) { i ->
            val selection = selections?.get(i)
            if (selection != null) ImmutableList.of(selection) else ImmutableList.of()
        }
        return buildTracks(mappedTrackInfo, listSelections)
    }

    /**
     * Returns [Tracks] built from [MappingTrackSelector.MappedTrackInfo] and [TrackSelection]s
     * for each renderer.
     *
     * @param mappedTrackInfo The [MappingTrackSelector.MappedTrackInfo]
     * @param selections The track selections, indexed by renderer. Null entries are not permitted. An
     *     empty list indicates that a renderer does not have any selected tracks.
     * @return The corresponding [Tracks].
     */
    @JvmStatic
    fun buildTracks(
        mappedTrackInfo: MappingTrackSelector.MappedTrackInfo,
        selections: Array<out List<TrackSelection>>,
    ): Tracks {
        val trackGroups = ImmutableList.builder<Tracks.Group>()
        for (rendererIndex in 0 until mappedTrackInfo.rendererCount) {
            val trackGroupArray = mappedTrackInfo.getTrackGroups(rendererIndex)
            val rendererTrackSelections = selections[rendererIndex]
            for (groupIndex in 0 until trackGroupArray.length) {
                val trackGroup = trackGroupArray[groupIndex]
                val adaptiveSupported =
                    mappedTrackInfo.getAdaptiveSupport(
                        rendererIndex, groupIndex, includeCapabilitiesExceededTracks = false,
                    ) != RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
                val trackSupport = IntArray(trackGroup.length)
                val selected = BooleanArray(trackGroup.length)
                for (trackIndex in 0 until trackGroup.length) {
                    trackSupport[trackIndex] =
                        mappedTrackInfo.getTrackSupport(rendererIndex, groupIndex, trackIndex)
                    var isTrackSelected = false
                    for (i in rendererTrackSelections.indices) {
                        val trackSelection = rendererTrackSelections[i]
                        if (trackSelection.getTrackGroup() == trackGroup &&
                            trackSelection.indexOf(trackIndex) != C.INDEX_UNSET
                        ) {
                            isTrackSelected = true
                            break
                        }
                    }
                    selected[trackIndex] = isTrackSelected
                }
                trackGroups.add(Tracks.Group(trackGroup, adaptiveSupported, trackSupport, selected))
            }
        }
        val unmappedTrackGroups = mappedTrackInfo.unmappedTrackGroups
        for (groupIndex in 0 until unmappedTrackGroups.length) {
            val trackGroup = unmappedTrackGroups[groupIndex]
            val trackSupport = IntArray(trackGroup.length)
            trackSupport.fill(C.FORMAT_UNSUPPORTED_TYPE)
            val selected = BooleanArray(trackGroup.length)
            trackGroups.add(
                Tracks.Group(trackGroup, /* adaptiveSupported= */ false, trackSupport, selected),
            )
        }
        return Tracks(trackGroups.build())
    }
}
