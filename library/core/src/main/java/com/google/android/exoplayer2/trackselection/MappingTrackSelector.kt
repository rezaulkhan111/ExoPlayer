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
package com.google.android.exoplayer2.trackselection

import android.util.Pair
import androidx.annotation.IntDef
import androidx.annotation.VisibleForTesting
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.C.FormatSupport
import com.google.android.exoplayer2.ExoPlaybackException
import com.google.android.exoplayer2.Renderer
import com.google.android.exoplayer2.RendererCapabilities
import com.google.android.exoplayer2.RendererCapabilities.AdaptiveSupport
import com.google.android.exoplayer2.RendererCapabilities.Capabilities
import com.google.android.exoplayer2.RendererConfiguration
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.source.MediaSource.MediaPeriodId
import com.google.android.exoplayer2.source.TrackGroup
import com.google.android.exoplayer2.source.TrackGroupArray
import com.google.android.exoplayer2.util.Util
import kotlin.annotation.MustBeDocumented
import kotlin.math.max
import kotlin.math.min

/**
 * Base class for [TrackSelector]s that first establish a mapping between [TrackGroup]s
 * and [Renderer]s, and then from that mapping create a [ExoTrackSelection] for each
 * renderer.
 */
abstract class MappingTrackSelector : TrackSelector() {

    /** Provides mapped track information for each renderer. */
    class MappedTrackInfo @VisibleForTesting internal constructor(
        private val rendererNames: Array<String>,
        private val rendererTrackTypes: IntArray,
        private val rendererTrackGroups: Array<TrackGroupArray>,
        private val rendererMixedMimeTypeAdaptiveSupports: IntArray,
        private val rendererFormatSupports: Array<Array<IntArray>>,
        val unmappedTrackGroups: TrackGroupArray,
    ) {
        /**
         * Levels of renderer support. Higher numerical values indicate higher levels of support. One of
         * [RENDERER_SUPPORT_NO_TRACKS], [RENDERER_SUPPORT_UNSUPPORTED_TRACKS],
         * [RENDERER_SUPPORT_EXCEEDS_CAPABILITIES_TRACKS] or [RENDERER_SUPPORT_PLAYABLE_TRACKS].
         */
        @MustBeDocumented
        @Retention(AnnotationRetention.SOURCE)
        @Target(
            AnnotationTarget.FIELD,
            AnnotationTarget.FUNCTION,
            AnnotationTarget.PROPERTY_GETTER,
            AnnotationTarget.PROPERTY_SETTER,
            AnnotationTarget.VALUE_PARAMETER,
            AnnotationTarget.LOCAL_VARIABLE,
            AnnotationTarget.TYPE,
        )
        @IntDef(
            RENDERER_SUPPORT_NO_TRACKS,
            RENDERER_SUPPORT_UNSUPPORTED_TRACKS,
            RENDERER_SUPPORT_EXCEEDS_CAPABILITIES_TRACKS,
            RENDERER_SUPPORT_PLAYABLE_TRACKS,
        )
        annotation class RendererSupport

        companion object {
            /** The renderer does not have any associated tracks. */
            const val RENDERER_SUPPORT_NO_TRACKS = 0

            /**
             * The renderer has tracks mapped to it, but all are unsupported. In other words,
             * [getTrackSupport] returns [C.FORMAT_UNSUPPORTED_DRM],
             * [C.FORMAT_UNSUPPORTED_SUBTYPE] or [C.FORMAT_UNSUPPORTED_TYPE] for all tracks mapped to
             * the renderer.
             */
            const val RENDERER_SUPPORT_UNSUPPORTED_TRACKS = 1

            /**
             * The renderer has tracks mapped to it and at least one is of a supported type, but all such
             * tracks exceed the renderer's capabilities. In other words, [getTrackSupport] returns
             * [C.FORMAT_EXCEEDS_CAPABILITIES] for at least one track mapped to the renderer, but does
             * not return [C.FORMAT_HANDLED] for any tracks mapped to the renderer.
             */
            const val RENDERER_SUPPORT_EXCEEDS_CAPABILITIES_TRACKS = 2

            /**
             * The renderer has tracks mapped to it, and at least one such track is playable. In other
             * words, [getTrackSupport] returns [C.FORMAT_HANDLED] for at least one track mapped to the
             * renderer.
             */
            const val RENDERER_SUPPORT_PLAYABLE_TRACKS = 3
        }

        /** Returns the number of renderers. */
        val rendererCount: Int = rendererTrackTypes.size

        /**
         * Returns the name of the renderer at a given index.
         *
         * @see Renderer.getName
         * @param rendererIndex The renderer index.
         * @return The name of the renderer.
         */
        fun getRendererName(rendererIndex: Int): String {
            return rendererNames[rendererIndex]
        }

        /**
         * Returns the track type that the renderer at a given index handles.
         *
         * @see Renderer.getTrackType
         * @param rendererIndex The renderer index.
         * @return The [C.TrackType] of the renderer.
         */
        fun getRendererType(rendererIndex: Int): Int {
            return rendererTrackTypes[rendererIndex]
        }

        /**
         * Returns the [TrackGroup]s mapped to the renderer at the specified index.
         *
         * @param rendererIndex The renderer index.
         * @return The corresponding [TrackGroup]s.
         */
        fun getTrackGroups(rendererIndex: Int): TrackGroupArray {
            return rendererTrackGroups[rendererIndex]
        }

        /**
         * Returns the extent to which a renderer can play the tracks that are mapped to it.
         *
         * @param rendererIndex The renderer index.
         * @return The [RendererSupport].
         */
        @RendererSupport
        fun getRendererSupport(rendererIndex: Int): Int {
            var bestRendererSupport = RENDERER_SUPPORT_NO_TRACKS
            val rendererFormatSupport = rendererFormatSupports[rendererIndex]
            for (trackGroupFormatSupport in rendererFormatSupport) {
                for (trackFormatSupport in trackGroupFormatSupport) {
                    val trackRendererSupport = when (RendererCapabilities.getFormatSupport(trackFormatSupport)) {
                        C.FORMAT_HANDLED -> return RENDERER_SUPPORT_PLAYABLE_TRACKS
                        C.FORMAT_EXCEEDS_CAPABILITIES -> RENDERER_SUPPORT_EXCEEDS_CAPABILITIES_TRACKS
                        C.FORMAT_UNSUPPORTED_TYPE, C.FORMAT_UNSUPPORTED_SUBTYPE, C.FORMAT_UNSUPPORTED_DRM -> RENDERER_SUPPORT_UNSUPPORTED_TRACKS
                        else -> throw IllegalStateException()
                    }
                    bestRendererSupport = max(bestRendererSupport, trackRendererSupport)
                }
            }
            return bestRendererSupport
        }

        /**
         * Returns the extent to which tracks of a specified type are supported. This is the best level
         * of support obtained from [getRendererSupport] for all renderers that handle the
         * specified type. If no such renderers exist then [RENDERER_SUPPORT_NO_TRACKS] is
         * returned.
         *
         * @param trackType The [C.TrackType track type].
         * @return The [RendererSupport].
         */
        @RendererSupport
        fun getTypeSupport(trackType: Int): Int {
            var bestRendererSupport = RENDERER_SUPPORT_NO_TRACKS
            for (i in 0 until rendererCount) {
                if (rendererTrackTypes[i] == trackType) {
                    bestRendererSupport = max(bestRendererSupport, getRendererSupport(i))
                }
            }
            return bestRendererSupport
        }

        /**
         * Returns the [Capabilities] of the renderer for an individual track.
         *
         * @param rendererIndex The renderer index.
         * @param groupIndex The index of the track group to which the track belongs.
         * @param trackIndex The index of the track within the track group.
         * @return The [Capabilities].
         */
        fun getCapabilities(rendererIndex: Int, groupIndex: Int, trackIndex: Int): Int {
            return rendererFormatSupports[rendererIndex][groupIndex][trackIndex]
        }

        /**
         * Returns the extent to which an individual track is supported by the renderer.
         *
         * @param rendererIndex The renderer index.
         * @param groupIndex The index of the track group to which the track belongs.
         * @param trackIndex The index of the track within the track group.
         * @return The [FormatSupport].
         */
        fun getTrackSupport(rendererIndex: Int, groupIndex: Int, trackIndex: Int): Int {
            return RendererCapabilities.getFormatSupport(
                getCapabilities(rendererIndex, groupIndex, trackIndex),
            )
        }

        /**
         * Returns the extent to which a renderer supports adaptation between supported tracks in a
         * specified [TrackGroup].
         *
         * Tracks for which [getTrackSupport] returns [C.FORMAT_HANDLED] are always considered.
         * Tracks for which [getTrackSupport] returns [C.FORMAT_EXCEEDS_CAPABILITIES] are also
         * considered if `includeCapabilitiesExceededTracks` is set to `true`. Tracks for which
         * [getTrackSupport] returns [C.FORMAT_UNSUPPORTED_DRM], [C.FORMAT_UNSUPPORTED_TYPE] or
         * [C.FORMAT_UNSUPPORTED_SUBTYPE] are never considered.
         *
         * @param rendererIndex The renderer index.
         * @param groupIndex The index of the track group.
         * @param includeCapabilitiesExceededTracks Whether tracks that exceed the capabilities of the
         *     renderer are included when determining support.
         * @return The [AdaptiveSupport].
         */
        fun getAdaptiveSupport(
            rendererIndex: Int,
            groupIndex: Int,
            includeCapabilitiesExceededTracks: Boolean,
        ): Int {
            val trackCount = rendererTrackGroups[rendererIndex][groupIndex].length
            // Iterate over the tracks in the group, recording the indices of those to consider.
            val trackIndices = IntArray(trackCount)
            var trackIndexCount = 0
            for (i in 0 until trackCount) {
                val fixedSupport = getTrackSupport(rendererIndex, groupIndex, i)
                if ((fixedSupport == C.FORMAT_HANDLED) ||
                    (includeCapabilitiesExceededTracks && fixedSupport == C.FORMAT_EXCEEDS_CAPABILITIES)
                ) {
                    trackIndices[trackIndexCount++] = i
                }
            }
            val trimmedTrackIndices = trackIndices.copyOf(trackIndexCount)
            return getAdaptiveSupport(rendererIndex, groupIndex, trimmedTrackIndices)
        }

        /**
         * Returns the extent to which a renderer supports adaptation between specified tracks within a
         * [TrackGroup].
         *
         * @param rendererIndex The renderer index.
         * @param groupIndex The index of the track group.
         * @return The [AdaptiveSupport].
         */
        fun getAdaptiveSupport(
            rendererIndex: Int,
            groupIndex: Int,
            trackIndices: IntArray,
        ): Int {
            var handledTrackCount = 0
            var adaptiveSupport = RendererCapabilities.ADAPTIVE_SEAMLESS
            var multipleMimeTypes = false
            var firstSampleMimeType: String? = null
            for (i in trackIndices.indices) {
                val trackIndex = trackIndices[i]
                val sampleMimeType =
                    rendererTrackGroups[rendererIndex][groupIndex].getFormat(trackIndex).sampleMimeType
                if (handledTrackCount++ == 0) {
                    firstSampleMimeType = sampleMimeType
                } else {
                    multipleMimeTypes = multipleMimeTypes or !Util.areEqual(firstSampleMimeType, sampleMimeType)
                }
                adaptiveSupport = min(
                    adaptiveSupport,
                    RendererCapabilities.getAdaptiveSupport(
                        rendererFormatSupports[rendererIndex][groupIndex][i],
                    ),
                )
            }
            return if (multipleMimeTypes) {
                min(adaptiveSupport, rendererMixedMimeTypeAdaptiveSupports[rendererIndex])
            } else {
                adaptiveSupport
            }
        }
    }

    /**
     * Returns the mapping information for the currently active track selection, or null if no
     * selection is currently active.
     */
    var currentMappedTrackInfo: MappedTrackInfo? = null
        private set

    // TrackSelector implementation.

    override fun onSelectionActivated(info: Any?) {
        currentMappedTrackInfo = info as MappedTrackInfo?
    }

    @Throws(ExoPlaybackException::class)
    override fun selectTracks(
        rendererCapabilities: Array<RendererCapabilities>,
        trackGroups: TrackGroupArray,
        periodId: MediaPeriodId,
        timeline: Timeline,
    ): TrackSelectorResult {
        // Structures into which data will be written during the selection. The extra item at the end
        // of each array is to store data associated with track groups that cannot be associated with
        // any renderer.
        val rendererTrackGroupCounts = IntArray(rendererCapabilities.size + 1)
        val rendererTrackGroups =
            Array(rendererCapabilities.size + 1) { arrayOfNulls<TrackGroup>(trackGroups.length) }
        val rendererFormatSupports =
            Array(rendererCapabilities.size + 1) { arrayOfNulls<IntArray>(trackGroups.length) }

        // Determine the extent to which each renderer supports mixed mimeType adaptation.
        val rendererMixedMimeTypeAdaptationSupports =
            getMixedMimeTypeAdaptationSupports(rendererCapabilities)

        // Associate each track group to a preferred renderer, and evaluate the support that the
        // renderer provides for each track in the group.
        for (groupIndex in 0 until trackGroups.length) {
            val group = trackGroups[groupIndex]
            // Associate the group to a preferred renderer.
            val preferUnassociatedRenderer = group.type == C.TRACK_TYPE_METADATA
            val rendererIndex =
                findRenderer(
                    rendererCapabilities, group, rendererTrackGroupCounts, preferUnassociatedRenderer,
                )
            // Evaluate the support that the renderer provides for each track in the group.
            val rendererFormatSupport =
                if (rendererIndex == rendererCapabilities.size) {
                    IntArray(group.length)
                } else {
                    getFormatSupport(rendererCapabilities[rendererIndex], group)
                }
            // Stash the results.
            val rendererTrackGroupCount = rendererTrackGroupCounts[rendererIndex]
            rendererTrackGroups[rendererIndex][rendererTrackGroupCount] = group
            rendererFormatSupports[rendererIndex][rendererTrackGroupCount] = rendererFormatSupport
            rendererTrackGroupCounts[rendererIndex]++
        }

        // Create a track group array for each renderer, and trim each rendererFormatSupports entry.
        val rendererTrackGroupArrays = Array(rendererCapabilities.size) { TrackGroupArray() }
        val rendererNames = Array(rendererCapabilities.size) { "" }
        val rendererTrackTypes = IntArray(rendererCapabilities.size)
        val trimmedRendererFormatSupports = Array(rendererCapabilities.size) { arrayOf<IntArray>() }

        for (i in rendererCapabilities.indices) {
            val rendererTrackGroupCount = rendererTrackGroupCounts[i]
            @Suppress("UNCHECKED_CAST")
            val copiedGroups = Util.nullSafeArrayCopy(rendererTrackGroups[i], rendererTrackGroupCount) as Array<TrackGroup>
            rendererTrackGroupArrays[i] = TrackGroupArray(*copiedGroups)
            @Suppress("UNCHECKED_CAST")
            trimmedRendererFormatSupports[i] =
                Util.nullSafeArrayCopy(rendererFormatSupports[i], rendererTrackGroupCount) as Array<IntArray>
            rendererNames[i] = rendererCapabilities[i].getName() ?: ""
            rendererTrackTypes[i] = rendererCapabilities[i].getTrackType()
        }

        // Create a track group array for track groups not mapped to a renderer.
        val unmappedTrackGroupCount = rendererTrackGroupCounts[rendererCapabilities.size]
        @Suppress("UNCHECKED_CAST")
        val copiedUnmappedGroups =
            Util.nullSafeArrayCopy(rendererTrackGroups[rendererCapabilities.size], unmappedTrackGroupCount) as Array<TrackGroup>
        val unmappedTrackGroupArray = TrackGroupArray(*copiedUnmappedGroups)

        // Package up the track information and selections.
        val mappedTrackInfo =
            MappedTrackInfo(
                rendererNames,
                rendererTrackTypes,
                rendererTrackGroupArrays,
                rendererMixedMimeTypeAdaptationSupports,
                trimmedRendererFormatSupports,
                unmappedTrackGroupArray,
            )

        val result =
            selectTracks(
                mappedTrackInfo,
                trimmedRendererFormatSupports,
                rendererMixedMimeTypeAdaptationSupports,
                periodId,
                timeline,
            )

        val tracks = TrackSelectionUtil.buildTracks(mappedTrackInfo, result.second)

        return TrackSelectorResult(result.first, result.second, tracks, mappedTrackInfo)
    }

    /**
     * Given mapped track information, returns a track selection and configuration for each renderer.
     *
     * @param mappedTrackInfo Mapped track information.
     * @param rendererFormatSupports The [Capabilities] for each mapped track, indexed by
     *     renderer, track group and track (in that order).
     * @param rendererMixedMimeTypeAdaptationSupport The [AdaptiveSupport] for mixed MIME type
     *     adaptation for the renderer.
     * @param mediaPeriodId The [MediaPeriodId] of the period for which tracks are to be
     *     selected.
     * @param timeline The [Timeline] holding the period for which tracks are to be selected.
     * @return A pair consisting of the track selections and configurations for each renderer. A null
     *     configuration indicates the renderer should be disabled, in which case the track selection
     *     will also be null. A track selection may also be null for a non-disabled renderer if [ ] is [C.TRACK_TYPE_NONE].
     * @throws ExoPlaybackException If an error occurs while selecting the tracks.
     */
    @Throws(ExoPlaybackException::class)
    protected abstract fun selectTracks(
        mappedTrackInfo: MappedTrackInfo,
        rendererFormatSupports: Array<Array<IntArray>>,
        rendererMixedMimeTypeAdaptationSupport: IntArray,
        mediaPeriodId: MediaPeriodId,
        timeline: Timeline,
    ): Pair<Array<RendererConfiguration?>, Array<ExoTrackSelection?>>

    companion object {
        /**
         * Finds the renderer to which the provided [TrackGroup] should be mapped.
         */
        @Throws(ExoPlaybackException::class)
        private fun findRenderer(
            rendererCapabilities: Array<RendererCapabilities>,
            group: TrackGroup,
            rendererTrackGroupCounts: IntArray,
            preferUnassociatedRenderer: Boolean,
        ): Int {
            var bestRendererIndex = rendererCapabilities.size
            var bestFormatSupportLevel = C.FORMAT_UNSUPPORTED_TYPE
            var bestRendererIsUnassociated = true
            for (rendererIndex in rendererCapabilities.indices) {
                val rendererCapability = rendererCapabilities[rendererIndex]
                var formatSupportLevel = C.FORMAT_UNSUPPORTED_TYPE
                for (trackIndex in 0 until group.length) {
                    val trackFormatSupportLevel =
                        RendererCapabilities.getFormatSupport(
                            rendererCapability.supportsFormat(group.getFormat(trackIndex)),
                        )
                    formatSupportLevel = max(formatSupportLevel, trackFormatSupportLevel)
                }
                val rendererIsUnassociated = rendererTrackGroupCounts[rendererIndex] == 0
                if (formatSupportLevel > bestFormatSupportLevel ||
                    (formatSupportLevel == bestFormatSupportLevel &&
                        preferUnassociatedRenderer &&
                        !bestRendererIsUnassociated &&
                        rendererIsUnassociated)
                ) {
                    bestRendererIndex = rendererIndex
                    bestFormatSupportLevel = formatSupportLevel
                    bestRendererIsUnassociated = rendererIsUnassociated
                }
            }
            return bestRendererIndex
        }

        /**
         * Calls [RendererCapabilities.supportsFormat] for each track in the specified [TrackGroup],
         * returning the results in an array.
         */
        @Throws(ExoPlaybackException::class)
        private fun getFormatSupport(
            rendererCapabilities: RendererCapabilities,
            group: TrackGroup,
        ): IntArray {
            val formatSupport = IntArray(group.length)
            for (i in 0 until group.length) {
                formatSupport[i] = rendererCapabilities.supportsFormat(group.getFormat(i))
            }
            return formatSupport
        }

        /**
         * Calls [RendererCapabilities.supportsMixedMimeTypeAdaptation] for each renderer,
         * returning the results in an array.
         */
        @Throws(ExoPlaybackException::class)
        private fun getMixedMimeTypeAdaptationSupports(
            rendererCapabilities: Array<RendererCapabilities>,
        ): IntArray {
            val mixedMimeTypeAdaptationSupport = IntArray(rendererCapabilities.size)
            for (i in mixedMimeTypeAdaptationSupport.indices) {
                mixedMimeTypeAdaptationSupport[i] = rendererCapabilities[i].supportsMixedMimeTypeAdaptation()
            }
            return mixedMimeTypeAdaptationSupport
        }
    }
}
