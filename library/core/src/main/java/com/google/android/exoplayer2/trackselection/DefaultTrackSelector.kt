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

import android.content.Context
import android.graphics.Point
import android.media.AudioFormat
import android.media.AudioManager
import android.media.Spatializer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Pair
import android.util.SparseArray
import android.util.SparseBooleanArray
import androidx.annotation.GuardedBy
import androidx.annotation.RequiresApi
import com.google.android.exoplayer2.Bundleable
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ExoPlaybackException
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.RendererCapabilities
import com.google.android.exoplayer2.RendererCapabilities.Capabilities
import com.google.android.exoplayer2.RendererConfiguration
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.audio.AudioAttributes
import com.google.android.exoplayer2.source.MediaSource.MediaPeriodId
import com.google.android.exoplayer2.source.TrackGroup
import com.google.android.exoplayer2.source.TrackGroupArray
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkStateNotNull
import com.google.android.exoplayer2.util.BundleableUtil
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.Util
import com.google.android.exoplayer2.util.Util.castNonNull
import com.google.common.base.Predicate
import com.google.common.collect.ComparisonChain
import com.google.common.collect.ImmutableList
import com.google.common.collect.Ordering
import com.google.common.primitives.Ints
import java.util.Arrays
import java.util.Collections.max

/**
 * A default [TrackSelector] suitable for most use cases.
 */
open class DefaultTrackSelector : MappingTrackSelector {

    companion object {
        private const val TAG = "DefaultTrackSelector"
        private const val AUDIO_CHANNEL_COUNT_CONSTRAINTS_WARN_MESSAGE =
            "Audio channel count constraints cannot be applied without reference to Context. Build the" +
                " track selector instance with one of the non-deprecated constructors that take a" +
                " Context argument."

        /** Track is not eligible for selection. */
        const val SELECTION_ELIGIBILITY_NO = 0

        /** Track is eligible for a fixed selection with one track. */
        const val SELECTION_ELIGIBILITY_FIXED = 1

        /**
         * Track is eligible for both a fixed selection and as part of an adaptive selection with multiple
         * tracks.
         */
        const val SELECTION_ELIGIBILITY_ADAPTIVE = 2

        private const val FRACTION_TO_CONSIDER_FULLSCREEN = 0.98f

        private val FORMAT_VALUE_ORDERING: Ordering<Int> =
            Ordering.from { first: Int, second: Int ->
                if (first == Format.NO_VALUE) {
                    if (second == Format.NO_VALUE) 0 else -1
                } else {
                    if (second == Format.NO_VALUE) 1 else first - second
                }
            }

        private val NO_ORDER: Ordering<Int> = Ordering.from { _, _ -> 0 }

        /** Returns true if format handled or exceeds capabilities if allowed. */
        @JvmStatic
        protected fun isSupported(
            formatSupport: Int,
            allowExceedsCapabilities: Boolean
        ): Boolean {
            val maskedSupport = RendererCapabilities.getFormatSupport(formatSupport)
            return maskedSupport == C.FORMAT_HANDLED ||
                (allowExceedsCapabilities && maskedSupport == C.FORMAT_EXCEEDS_CAPABILITIES)
        }

        /** Normalizes language string. */
        @JvmStatic
        protected fun normalizeUndeterminedLanguageToNull(language: String?): String? {
            return if (TextUtils.isEmpty(language) || TextUtils.equals(language, C.LANGUAGE_UNDETERMINED)) {
                null
            } else {
                language
            }
        }

        /** Returns language score. */
        @JvmStatic
        protected fun getFormatLanguageScore(
            format: Format,
            language: String?,
            allowUndeterminedFormatLanguage: Boolean
        ): Int {
            if (!TextUtils.isEmpty(language) && language == format.language) {
                return 4
            }
            val normLanguage = normalizeUndeterminedLanguageToNull(language)
            val formatLanguage = normalizeUndeterminedLanguageToNull(format.language)
            if (formatLanguage == null || normLanguage == null) {
                return if (allowUndeterminedFormatLanguage && formatLanguage == null) 1 else 0
            }
            if (formatLanguage.startsWith(normLanguage) || normLanguage.startsWith(formatLanguage)) {
                return 3
            }
            val formatMainLanguage = Util.splitAtFirst(formatLanguage, "-")[0]
            val queryMainLanguage = Util.splitAtFirst(normLanguage, "-")[0]
            return if (formatMainLanguage == queryMainLanguage) 2 else 0
        }

        private fun getMaxVideoPixelsToRetainForViewport(
            group: TrackGroup,
            viewportWidth: Int,
            viewportHeight: Int,
            orientationMayChange: Boolean
        ): Int {
            if (viewportWidth == Int.MAX_VALUE || viewportHeight == Int.MAX_VALUE) {
                return Int.MAX_VALUE
            }
            var maxVideoPixelsToRetain = Int.MAX_VALUE
            for (i in 0 until group.length) {
                val format = group.getFormat(i)
                if (format.width > 0 && format.height > 0) {
                    val maxVideoSizeInViewport =
                        getMaxVideoSizeInViewport(
                            orientationMayChange,
                            viewportWidth,
                            viewportHeight,
                            format.width,
                            format.height
                        )
                    val videoPixels = format.width * format.height
                    if (format.width >= (maxVideoSizeInViewport.x * FRACTION_TO_CONSIDER_FULLSCREEN).toInt() &&
                        format.height >= (maxVideoSizeInViewport.y * FRACTION_TO_CONSIDER_FULLSCREEN).toInt() &&
                        videoPixels < maxVideoPixelsToRetain
                    ) {
                        maxVideoPixelsToRetain = videoPixels
                    }
                }
            }
            return maxVideoPixelsToRetain
        }

        private fun getMaxVideoSizeInViewport(
            orientationMayChange: Boolean,
            viewportWidth: Int,
            viewportHeight: Int,
            videoWidth: Int,
            videoHeight: Int
        ): Point {
            var width = viewportWidth
            var height = viewportHeight
            if (orientationMayChange && (videoWidth > videoHeight) != (width > height)) {
                val temp = width
                width = height
                height = temp
            }

            return if (videoWidth * height >= videoHeight * width) {
                Point(width, Util.ceilDivide(width * videoHeight, videoWidth))
            } else {
                Point(Util.ceilDivide(height * videoWidth, videoHeight), height)
            }
        }

        private fun getRoleFlagMatchScore(trackRoleFlags: Int, preferredRoleFlags: Int): Int {
            if (trackRoleFlags != 0 && trackRoleFlags == preferredRoleFlags) {
                return Int.MAX_VALUE
            }
            return Integer.bitCount(trackRoleFlags and preferredRoleFlags)
        }

        private fun getVideoCodecPreferenceScore(mimeType: String?): Int {
            if (mimeType == null) {
                return 0
            }
            return when (mimeType) {
                MimeTypes.VIDEO_DOLBY_VISION -> 5
                MimeTypes.VIDEO_AV1 -> 4
                MimeTypes.VIDEO_H265 -> 3
                MimeTypes.VIDEO_VP9 -> 2
                MimeTypes.VIDEO_H264 -> 1
                else -> 0
            }
        }

        private fun isDolbyAudio(format: Format): Boolean {
            val sampleMimeType = format.sampleMimeType ?: return false
            return when (sampleMimeType) {
                MimeTypes.AUDIO_AC3,
                MimeTypes.AUDIO_E_AC3,
                MimeTypes.AUDIO_E_AC3_JOC,
                MimeTypes.AUDIO_AC4 -> true
                else -> false
            }
        }

        private fun applyTrackSelectionOverrides(
            mappedTrackInfo: MappedTrackInfo,
            params: TrackSelectionParameters,
            outDefinitions: Array<ExoTrackSelection.Definition?>
        ) {
            val rendererCount = mappedTrackInfo.rendererCount
            val overridesByType = HashMap<Int, TrackSelectionOverride>()
            for (rendererIndex in 0 until rendererCount) {
                collectTrackSelectionOverrides(
                    mappedTrackInfo.getTrackGroups(rendererIndex), params, overridesByType
                )
            }
            collectTrackSelectionOverrides(
                mappedTrackInfo.unmappedTrackGroups, params, overridesByType
            )

            for (rendererIndex in 0 until rendererCount) {
                val trackType = mappedTrackInfo.getRendererType(rendererIndex)
                val overrideForType = overridesByType[trackType] ?: continue
                val selection: ExoTrackSelection.Definition? =
                    if (overrideForType.trackIndices.isNotEmpty() &&
                        mappedTrackInfo.getTrackGroups(rendererIndex).indexOf(overrideForType.mediaTrackGroup) != -1
                    ) {
                        ExoTrackSelection.Definition(
                            overrideForType.mediaTrackGroup,
                            Ints.toArray(overrideForType.trackIndices)
                        )
                    } else {
                        null
                    }
                outDefinitions[rendererIndex] = selection
            }
        }

        private fun collectTrackSelectionOverrides(
            trackGroups: TrackGroupArray,
            params: TrackSelectionParameters,
            overridesByType: MutableMap<Int, TrackSelectionOverride>
        ) {
            for (trackGroupIndex in 0 until trackGroups.length) {
                val trackGroup = trackGroups.get(trackGroupIndex)
                val override = params.overrides[trackGroup] ?: continue
                val existingOverride = overridesByType[override.getType()]
                if (existingOverride == null ||
                    (existingOverride.trackIndices.isEmpty() && override.trackIndices.isNotEmpty())
                ) {
                    overridesByType[override.getType()] = override
                }
            }
        }

        @Suppress("deprecation")
        private fun applyLegacyRendererOverrides(
            mappedTrackInfo: MappedTrackInfo,
            params: Parameters,
            outDefinitions: Array<ExoTrackSelection.Definition?>
        ) {
            val rendererCount = mappedTrackInfo.rendererCount
            for (rendererIndex in 0 until rendererCount) {
                val trackGroups = mappedTrackInfo.getTrackGroups(rendererIndex)
                if (!params.hasSelectionOverride(rendererIndex, trackGroups)) {
                    continue
                }
                val override = params.getSelectionOverride(rendererIndex, trackGroups)
                val selection: ExoTrackSelection.Definition? =
                    if (override != null && override.tracks.isNotEmpty()) {
                        ExoTrackSelection.Definition(
                            trackGroups.get(override.groupIndex), override.tracks, override.type
                        )
                    } else {
                        null
                    }
                outDefinitions[rendererIndex] = selection
            }
        }

        private fun maybeConfigureRenderersForTunneling(
            mappedTrackInfo: MappedTrackInfo,
            renderererFormatSupports: Array<Array<IntArray>>,
            rendererConfigurations: Array<RendererConfiguration?>,
            trackSelections: Array<ExoTrackSelection?>
        ) {
            var tunnelingAudioRendererIndex = -1
            var tunnelingVideoRendererIndex = -1
            var enableTunneling = true
            for (i in 0 until mappedTrackInfo.rendererCount) {
                val rendererType = mappedTrackInfo.getRendererType(i)
                val trackSelection = trackSelections[i]
                if ((rendererType == C.TRACK_TYPE_AUDIO || rendererType == C.TRACK_TYPE_VIDEO) &&
                    trackSelection != null
                ) {
                    if (rendererSupportsTunneling(
                            renderererFormatSupports[i],
                            mappedTrackInfo.getTrackGroups(i),
                            trackSelection
                        )
                    ) {
                        if (rendererType == C.TRACK_TYPE_AUDIO) {
                            if (tunnelingAudioRendererIndex != -1) {
                                enableTunneling = false
                                break
                            } else {
                                tunnelingAudioRendererIndex = i
                            }
                        } else {
                            if (tunnelingVideoRendererIndex != -1) {
                                enableTunneling = false
                                break
                            } else {
                                tunnelingVideoRendererIndex = i
                            }
                        }
                    }
                }
            }
            enableTunneling = enableTunneling && tunnelingAudioRendererIndex != -1 && tunnelingVideoRendererIndex != -1
            if (enableTunneling) {
                val tunnelingRendererConfiguration = RendererConfiguration(/* tunneling= */ true)
                rendererConfigurations[tunnelingAudioRendererIndex] = tunnelingRendererConfiguration
                rendererConfigurations[tunnelingVideoRendererIndex] = tunnelingRendererConfiguration
            }
        }

        private fun rendererSupportsTunneling(
            formatSupport: Array<IntArray>,
            trackGroups: TrackGroupArray,
            selection: ExoTrackSelection?
        ): Boolean {
            if (selection == null) {
                return false
            }
            val trackGroupIndex = trackGroups.indexOf(selection.trackGroup)
            for (i in 0 until selection.length()) {
                val trackFormatSupport = formatSupport[trackGroupIndex][selection.getIndexInTrackGroup(i)]
                if (RendererCapabilities.getTunnelingSupport(trackFormatSupport) !=
                    RendererCapabilities.TUNNELING_SUPPORTED
                ) {
                    return false
                }
            }
            return true
        }
    }

    private val lock: Any = Any()
    @JvmField val context: Context?
    private val trackSelectionFactory: ExoTrackSelection.Factory
    private val deviceIsTV: Boolean

    @GuardedBy("lock")
    private var parameters: Parameters

    @GuardedBy("lock")
    private var spatializer: SpatializerWrapperV32? = null

    @GuardedBy("lock")
    private var audioAttributes: AudioAttributes = AudioAttributes.DEFAULT

    @Deprecated("Use DefaultTrackSelector(Context) instead.")
    constructor() : this(Parameters.DEFAULT_WITHOUT_CONTEXT, AdaptiveTrackSelection.Factory())

    constructor(context: Context) : this(context, AdaptiveTrackSelection.Factory())

    constructor(context: Context, trackSelectionFactory: ExoTrackSelection.Factory) : this(
        context,
        Parameters.getDefaults(context),
        trackSelectionFactory
    )

    constructor(context: Context, parameters: TrackSelectionParameters) : this(
        context,
        parameters,
        AdaptiveTrackSelection.Factory()
    )

    @Deprecated("Use DefaultTrackSelector(Context, TrackSelectionParameters, ExoTrackSelection.Factory)")
    constructor(
        parameters: TrackSelectionParameters,
        trackSelectionFactory: ExoTrackSelection.Factory
    ) : this(parameters, trackSelectionFactory, /* context= */ null)

    constructor(
        context: Context,
        parameters: TrackSelectionParameters,
        trackSelectionFactory: ExoTrackSelection.Factory
    ) : this(parameters, trackSelectionFactory, context)

    private constructor(
        parameters: TrackSelectionParameters,
        trackSelectionFactory: ExoTrackSelection.Factory,
        context: Context?
    ) {
        this.context = context?.applicationContext
        this.trackSelectionFactory = trackSelectionFactory
        this.parameters =
            if (parameters is Parameters) {
                parameters
            } else {
                val defaultParameters =
                    if (context == null) Parameters.DEFAULT_WITHOUT_CONTEXT else Parameters.getDefaults(context)
                defaultParameters.buildUpon().set(parameters).build()
            }
        this.deviceIsTV = context != null && Util.isTv(context)
        if (!deviceIsTV && context != null && Util.SDK_INT >= 32) {
            spatializer = SpatializerWrapperV32.tryCreateInstance(context)
        }
        if (this.parameters.constrainAudioChannelCountToDeviceCapabilities && context == null) {
            Log.w(TAG, AUDIO_CHANNEL_COUNT_CONSTRAINTS_WARN_MESSAGE)
        }
    }

    override fun release() {
        synchronized(lock) {
            if (Util.SDK_INT >= 32 && spatializer != null) {
                spatializer!!.release()
            }
        }
        super.release()
    }

    override fun getParameters(): Parameters {
        synchronized(lock) {
            return parameters
        }
    }

    override fun isSetParametersSupported(): Boolean {
        return true
    }

    override fun setParameters(parameters: TrackSelectionParameters) {
        if (parameters is Parameters) {
            setParametersInternal(parameters)
        }
        val mergedParameters = Parameters.Builder(getParameters()).set(parameters).build()
        setParametersInternal(mergedParameters)
    }

    override fun setAudioAttributes(audioAttributes: AudioAttributes) {
        var audioAttributesChanged: Boolean
        synchronized(lock) {
            audioAttributesChanged = this.audioAttributes != audioAttributes
            this.audioAttributes = audioAttributes
        }
        if (audioAttributesChanged) {
            maybeInvalidateForAudioChannelCountConstraints()
        }
    }

    @Deprecated("Use setParameters(Parameters.Builder) instead.")
    open fun setParameters(parametersBuilder: ParametersBuilder) {
        setParametersInternal(parametersBuilder.build())
    }

    open fun setParameters(parametersBuilder: Parameters.Builder) {
        setParametersInternal(parametersBuilder.build())
    }

    open fun buildUponParameters(): Parameters.Builder {
        return getParameters().buildUpon()
    }

    private fun setParametersInternal(parameters: Parameters) {
        var parametersChanged: Boolean
        synchronized(lock) {
            parametersChanged = this.parameters != parameters
            this.parameters = parameters
        }

        if (parametersChanged) {
            if (parameters.constrainAudioChannelCountToDeviceCapabilities && context == null) {
                Log.w(TAG, AUDIO_CHANNEL_COUNT_CONSTRAINTS_WARN_MESSAGE)
            }
            invalidate()
        }
    }

    override fun selectTracks(
        mappedTrackInfo: MappedTrackInfo,
        rendererFormatSupports: Array<Array<IntArray>>,
        rendererMixedMimeTypeAdaptationSupport: IntArray,
        mediaPeriodId: MediaPeriodId,
        timeline: Timeline
    ): Pair<Array<RendererConfiguration?>, Array<ExoTrackSelection?>> {
        var params: Parameters
        synchronized(lock) {
            params = parameters
            if (params.constrainAudioChannelCountToDeviceCapabilities &&
                Util.SDK_INT >= 32 &&
                spatializer != null
            ) {
                spatializer!!.ensureInitialized(this, checkStateNotNull(Looper.myLooper()))
            }
        }
        val rendererCount = mappedTrackInfo.rendererCount
        val definitions =
            selectAllTracks(
                mappedTrackInfo,
                rendererFormatSupports,
                rendererMixedMimeTypeAdaptationSupport,
                params
            )

        applyTrackSelectionOverrides(mappedTrackInfo, params, definitions)
        applyLegacyRendererOverrides(mappedTrackInfo, params, definitions)

        // Disable renderers if needed.
        for (i in 0 until rendererCount) {
            val rendererType = mappedTrackInfo.getRendererType(i)
            if (params.getRendererDisabled(i) || params.disabledTrackTypes.contains(rendererType)) {
                definitions[i] = null
            }
        }

        val rendererTrackSelections =
            trackSelectionFactory.createTrackSelections(
                definitions, bandwidthMeter, mediaPeriodId, timeline
            ) ?: arrayOfNulls(rendererCount)

        val rendererConfigurations = arrayOfNulls<RendererConfiguration>(rendererCount)
        for (i in 0 until rendererCount) {
            val rendererType = mappedTrackInfo.getRendererType(i)
            val forceRendererDisabled =
                params.getRendererDisabled(i) || params.disabledTrackTypes.contains(rendererType)
            val rendererEnabled =
                !forceRendererDisabled &&
                    (mappedTrackInfo.getRendererType(i) == C.TRACK_TYPE_NONE ||
                        rendererTrackSelections[i] != null)
            rendererConfigurations[i] = if (rendererEnabled) RendererConfiguration.DEFAULT else null
        }

        if (params.tunnelingEnabled) {
            maybeConfigureRenderersForTunneling(
                mappedTrackInfo, rendererFormatSupports, rendererConfigurations, rendererTrackSelections
            )
        }

        return Pair.create(rendererConfigurations, rendererTrackSelections)
    }

    protected open fun selectAllTracks(
        mappedTrackInfo: MappedTrackInfo,
        rendererFormatSupports: Array<Array<IntArray>>,
        rendererMixedMimeTypeAdaptationSupports: IntArray,
        params: Parameters
    ): Array<ExoTrackSelection.Definition?> {
        val rendererCount = mappedTrackInfo.rendererCount
        val definitions = arrayOfNulls<ExoTrackSelection.Definition>(rendererCount)

        val selectedVideo =
            selectVideoTrack(
                mappedTrackInfo,
                rendererFormatSupports,
                rendererMixedMimeTypeAdaptationSupports,
                params
            )
        if (selectedVideo != null) {
            definitions[selectedVideo.second] = selectedVideo.first
        }

        val selectedAudio =
            selectAudioTrack(
                mappedTrackInfo,
                rendererFormatSupports,
                rendererMixedMimeTypeAdaptationSupports,
                params
            )
        if (selectedAudio != null) {
            definitions[selectedAudio.second] = selectedAudio.first
        }

        val selectedAudioLanguage =
            if (selectedAudio != null && selectedAudio.first.tracks != null) {
                selectedAudio.first.group?.getFormat(selectedAudio.first.tracks!![0])?.language
            } else {
                null
            }
        val selectedText =
            selectTextTrack(mappedTrackInfo, rendererFormatSupports, params, selectedAudioLanguage)
        if (selectedText != null) {
            definitions[selectedText.second] = selectedText.first
        }

        for (i in 0 until rendererCount) {
            val trackType = mappedTrackInfo.getRendererType(i)
            if (trackType != C.TRACK_TYPE_VIDEO &&
                trackType != C.TRACK_TYPE_AUDIO &&
                trackType != C.TRACK_TYPE_TEXT
            ) {
                definitions[i] =
                    selectOtherTrack(
                        trackType, mappedTrackInfo.getTrackGroups(i), rendererFormatSupports[i], params
                    )
            }
        }

        return definitions
    }

    protected open fun selectVideoTrack(
        mappedTrackInfo: MappedTrackInfo,
        rendererFormatSupports: Array<Array<IntArray>>,
        mixedMimeTypeSupports: IntArray,
        params: Parameters
    ): Pair<ExoTrackSelection.Definition, Int>? {
        return selectTracksForType(
            C.TRACK_TYPE_VIDEO,
            mappedTrackInfo,
            rendererFormatSupports,
            TrackInfo.Factory { rendererIndex, group, support ->
                VideoTrackInfo.createForTrackGroup(
                    rendererIndex, group, params, support, mixedMimeTypeSupports[rendererIndex]
                )
            },
            Comparator { infos1, infos2 -> VideoTrackInfo.compareSelections(infos1, infos2) }
        )
    }

    protected open fun selectAudioTrack(
        mappedTrackInfo: MappedTrackInfo,
        rendererFormatSupports: Array<Array<IntArray>>,
        rendererMixedMimeTypeAdaptationSupports: IntArray,
        params: Parameters
    ): Pair<ExoTrackSelection.Definition, Int>? {
        var hasVideoRendererWithMappedTracks = false
        for (i in 0 until mappedTrackInfo.rendererCount) {
            if (C.TRACK_TYPE_VIDEO == mappedTrackInfo.getRendererType(i) &&
                mappedTrackInfo.getTrackGroups(i).length > 0
            ) {
                hasVideoRendererWithMappedTracks = true
                break
            }
        }
        val hasVideoFinal = hasVideoRendererWithMappedTracks
        return selectTracksForType(
            C.TRACK_TYPE_AUDIO,
            mappedTrackInfo,
            rendererFormatSupports,
            TrackInfo.Factory { rendererIndex, group, support ->
                AudioTrackInfo.createForTrackGroup(
                    rendererIndex,
                    group,
                    params,
                    support,
                    hasVideoFinal,
                    Predicate { format -> isAudioFormatWithinAudioChannelCountConstraints(format) }
                )
            },
            Comparator { infos1, infos2 -> AudioTrackInfo.compareSelections(infos1, infos2) }
        )
    }

    private fun isAudioFormatWithinAudioChannelCountConstraints(format: Format): Boolean {
        synchronized(lock) {
            return !parameters.constrainAudioChannelCountToDeviceCapabilities ||
                deviceIsTV ||
                format.channelCount <= 2 ||
                (isDolbyAudio(format) &&
                    (Util.SDK_INT < 32 ||
                        spatializer == null ||
                        !spatializer!!.isSpatializationSupported())) ||
                (Util.SDK_INT >= 32 &&
                    spatializer != null &&
                    spatializer!!.isSpatializationSupported() &&
                    spatializer!!.isAvailable() &&
                    spatializer!!.isEnabled() &&
                    spatializer!!.canBeSpatialized(audioAttributes, format))
        }
    }

    protected open fun selectTextTrack(
        mappedTrackInfo: MappedTrackInfo,
        rendererFormatSupports: Array<Array<IntArray>>,
        params: Parameters,
        selectedAudioLanguage: String?
    ): Pair<ExoTrackSelection.Definition, Int>? {
        return selectTracksForType(
            C.TRACK_TYPE_TEXT,
            mappedTrackInfo,
            rendererFormatSupports,
            TrackInfo.Factory { rendererIndex, group, support ->
                TextTrackInfo.createForTrackGroup(
                    rendererIndex, group, params, support, selectedAudioLanguage
                )
            },
            Comparator { infos1, infos2 -> TextTrackInfo.compareSelections(infos1, infos2) }
        )
    }

    protected open fun selectOtherTrack(
        trackType: Int,
        groups: TrackGroupArray,
        formatSupport: Array<IntArray>,
        params: Parameters
    ): ExoTrackSelection.Definition? {
        var selectedGroup: TrackGroup? = null
        var selectedTrackIndex = 0
        var selectedTrackScore: OtherTrackScore? = null
        for (groupIndex in 0 until groups.length) {
            val trackGroup = groups.get(groupIndex)
            val trackFormatSupport = formatSupport[groupIndex]
            for (trackIndex in 0 until trackGroup.length) {
                if (isSupported(trackFormatSupport[trackIndex], params.exceedRendererCapabilitiesIfNecessary)) {
                    val format = trackGroup.getFormat(trackIndex)
                    val trackScore = OtherTrackScore(format, trackFormatSupport[trackIndex])
                    if (selectedTrackScore == null || trackScore.compareTo(selectedTrackScore) > 0) {
                        selectedGroup = trackGroup
                        selectedTrackIndex = trackIndex
                        selectedTrackScore = trackScore
                    }
                }
            }
        }
        return if (selectedGroup == null) null else ExoTrackSelection.Definition(selectedGroup, selectedTrackIndex)
    }

    private fun <T : TrackInfo<T>> selectTracksForType(
        trackType: Int,
        mappedTrackInfo: MappedTrackInfo,
        formatSupport: Array<Array<IntArray>>,
        trackInfoFactory: TrackInfo.Factory<T>,
        selectionComparator: Comparator<List<T>>
    ): Pair<ExoTrackSelection.Definition, Int>? {
        val possibleSelections = ArrayList<List<T>>()
        val rendererCount = mappedTrackInfo.rendererCount
        for (rendererIndex in 0 until rendererCount) {
            if (trackType == mappedTrackInfo.getRendererType(rendererIndex)) {
                val groups = mappedTrackInfo.getTrackGroups(rendererIndex)
                for (groupIndex in 0 until groups.length) {
                    val trackGroup = groups.get(groupIndex)
                    val groupSupport = formatSupport[rendererIndex][groupIndex]
                    val trackInfos = trackInfoFactory.create(rendererIndex, trackGroup, groupSupport)
                    val usedTrackInSelection = BooleanArray(trackGroup.length)
                    for (trackIndex in 0 until trackGroup.length) {
                        val trackInfo = trackInfos[trackIndex]
                        val eligibility = trackInfo.getSelectionEligibility()
                        if (usedTrackInSelection[trackIndex] || eligibility == SELECTION_ELIGIBILITY_NO) {
                            continue
                        }
                        val selection: List<T>
                        if (eligibility == SELECTION_ELIGIBILITY_FIXED) {
                            selection = ImmutableList.of(trackInfo)
                        } else {
                            selection = ArrayList()
                            selection.add(trackInfo)
                            for (i in trackIndex + 1 until trackGroup.length) {
                                val otherTrackInfo = trackInfos[i]
                                if (otherTrackInfo.getSelectionEligibility() == SELECTION_ELIGIBILITY_ADAPTIVE) {
                                    if (trackInfo.isCompatibleForAdaptationWith(otherTrackInfo)) {
                                        selection.add(otherTrackInfo)
                                        usedTrackInSelection[i] = true
                                    }
                                }
                            }
                        }
                        possibleSelections.add(selection)
                    }
                }
            }
        }
        if (possibleSelections.isEmpty()) {
            return null
        }
        val bestSelection = max(possibleSelections, selectionComparator)
        val trackIndices = IntArray(bestSelection.size)
        for (i in bestSelection.indices) {
            trackIndices[i] = bestSelection[i].trackIndex
        }
        val firstTrackInfo = bestSelection[0]
        return Pair.create(
            ExoTrackSelection.Definition(firstTrackInfo.trackGroup, *trackIndices),
            firstTrackInfo.rendererIndex
        )
    }

    private fun maybeInvalidateForAudioChannelCountConstraints() {
        var shouldInvalidate: Boolean
        synchronized(lock) {
            shouldInvalidate =
                parameters.constrainAudioChannelCountToDeviceCapabilities &&
                    !deviceIsTV &&
                    Util.SDK_INT >= 32 &&
                    spatializer != null &&
                    spatializer!!.isSpatializationSupported()
        }
        if (shouldInvalidate) {
            invalidate()
        }
    }

    // ParametersBuilder and Parameters classes

    @Deprecated("Use Parameters.Builder instead.")
    class ParametersBuilder : TrackSelectionParameters.Builder {
        private val delegate: Parameters.Builder

        @Deprecated("Use ParametersBuilder(Context) instead.")
        constructor() : super() {
            delegate = Parameters.Builder()
        }

        constructor(context: Context) : super(context) {
            delegate = Parameters.Builder(context)
        }

        public override fun set(parameters: TrackSelectionParameters): ParametersBuilder {
            delegate.set(parameters)
            return this
        }

        override fun setMaxVideoSizeSd(): ParametersBuilder {
            delegate.setMaxVideoSizeSd()
            return this
        }

        override fun clearVideoSizeConstraints(): ParametersBuilder {
            delegate.clearVideoSizeConstraints()
            return this
        }

        override fun setMaxVideoSize(maxVideoWidth: Int, maxVideoHeight: Int): ParametersBuilder {
            delegate.setMaxVideoSize(maxVideoWidth, maxVideoHeight)
            return this
        }

        override fun setMaxVideoFrameRate(maxVideoFrameRate: Int): ParametersBuilder {
            delegate.setMaxVideoFrameRate(maxVideoFrameRate)
            return this
        }

        override fun setMaxVideoBitrate(maxVideoBitrate: Int): ParametersBuilder {
            delegate.setMaxVideoBitrate(maxVideoBitrate)
            return this
        }

        override fun setMinVideoSize(minVideoWidth: Int, minVideoHeight: Int): ParametersBuilder {
            delegate.setMinVideoSize(minVideoWidth, minVideoHeight)
            return this
        }

        override fun setMinVideoFrameRate(minVideoFrameRate: Int): ParametersBuilder {
            delegate.setMinVideoFrameRate(minVideoFrameRate)
            return this
        }

        override fun setMinVideoBitrate(minVideoBitrate: Int): ParametersBuilder {
            delegate.setMinVideoBitrate(minVideoBitrate)
            return this
        }

        fun setExceedVideoConstraintsIfNecessary(exceedVideoConstraintsIfNecessary: Boolean): ParametersBuilder {
            delegate.setExceedVideoConstraintsIfNecessary(exceedVideoConstraintsIfNecessary)
            return this
        }

        fun setAllowVideoMixedMimeTypeAdaptiveness(allowVideoMixedMimeTypeAdaptiveness: Boolean): ParametersBuilder {
            delegate.setAllowVideoMixedMimeTypeAdaptiveness(allowVideoMixedMimeTypeAdaptiveness)
            return this
        }

        fun setAllowVideoNonSeamlessAdaptiveness(allowVideoNonSeamlessAdaptiveness: Boolean): ParametersBuilder {
            delegate.setAllowVideoNonSeamlessAdaptiveness(allowVideoNonSeamlessAdaptiveness)
            return this
        }

        fun setAllowVideoMixedDecoderSupportAdaptiveness(allowVideoMixedDecoderSupportAdaptiveness: Boolean): ParametersBuilder {
            delegate.setAllowVideoMixedDecoderSupportAdaptiveness(allowVideoMixedDecoderSupportAdaptiveness)
            return this
        }

        override fun setViewportSizeToPhysicalDisplaySize(context: Context, viewportOrientationMayChange: Boolean): ParametersBuilder {
            delegate.setViewportSizeToPhysicalDisplaySize(context, viewportOrientationMayChange)
            return this
        }

        override fun clearViewportSizeConstraints(): ParametersBuilder {
            delegate.clearViewportSizeConstraints()
            return this
        }

        override fun setViewportSize(viewportWidth: Int, viewportHeight: Int, viewportOrientationMayChange: Boolean): ParametersBuilder {
            delegate.setViewportSize(viewportWidth, viewportHeight, viewportOrientationMayChange)
            return this
        }

        override fun setPreferredVideoMimeType(mimeType: String?): ParametersBuilder {
            delegate.setPreferredVideoMimeType(mimeType)
            return this
        }

        override fun setPreferredVideoMimeTypes(vararg mimeTypes: String?): ParametersBuilder {
            delegate.setPreferredVideoMimeTypes(*mimeTypes)
            return this
        }

        override fun setPreferredVideoRoleFlags(preferredVideoRoleFlags: Int): ParametersBuilder {
            delegate.setPreferredVideoRoleFlags(preferredVideoRoleFlags)
            return this
        }

        override fun setPreferredAudioLanguage(preferredAudioLanguage: String?): ParametersBuilder {
            delegate.setPreferredAudioLanguage(preferredAudioLanguage)
            return this
        }

        override fun setPreferredAudioLanguages(vararg preferredAudioLanguages: String?): ParametersBuilder {
            delegate.setPreferredAudioLanguages(*preferredAudioLanguages)
            return this
        }

        override fun setPreferredAudioRoleFlags(preferredAudioRoleFlags: Int): ParametersBuilder {
            delegate.setPreferredAudioRoleFlags(preferredAudioRoleFlags)
            return this
        }

        override fun setMaxAudioChannelCount(maxAudioChannelCount: Int): ParametersBuilder {
            delegate.setMaxAudioChannelCount(maxAudioChannelCount)
            return this
        }

        override fun setMaxAudioBitrate(maxAudioBitrate: Int): ParametersBuilder {
            delegate.setMaxAudioBitrate(maxAudioBitrate)
            return this
        }

        fun setExceedAudioConstraintsIfNecessary(exceedAudioConstraintsIfNecessary: Boolean): ParametersBuilder {
            delegate.setExceedAudioConstraintsIfNecessary(exceedAudioConstraintsIfNecessary)
            return this
        }

        fun setAllowAudioMixedMimeTypeAdaptiveness(allowAudioMixedMimeTypeAdaptiveness: Boolean): ParametersBuilder {
            delegate.setAllowAudioMixedMimeTypeAdaptiveness(allowAudioMixedMimeTypeAdaptiveness)
            return this
        }

        fun setAllowAudioMixedSampleRateAdaptiveness(allowAudioMixedSampleRateAdaptiveness: Boolean): ParametersBuilder {
            delegate.setAllowAudioMixedSampleRateAdaptiveness(allowAudioMixedSampleRateAdaptiveness)
            return this
        }

        fun setAllowAudioMixedChannelCountAdaptiveness(allowAudioMixedChannelCountAdaptiveness: Boolean): ParametersBuilder {
            delegate.setAllowAudioMixedChannelCountAdaptiveness(allowAudioMixedChannelCountAdaptiveness)
            return this
        }

        fun setAllowAudioMixedDecoderSupportAdaptiveness(allowAudioMixedDecoderSupportAdaptiveness: Boolean): ParametersBuilder {
            delegate.setAllowAudioMixedDecoderSupportAdaptiveness(allowAudioMixedDecoderSupportAdaptiveness)
            return this
        }

        override fun setPreferredAudioMimeType(mimeType: String?): ParametersBuilder {
            delegate.setPreferredAudioMimeType(mimeType)
            return this
        }

        override fun setPreferredAudioMimeTypes(vararg mimeTypes: String?): ParametersBuilder {
            delegate.setPreferredAudioMimeTypes(*mimeTypes)
            return this
        }

        override fun setPreferredTextLanguageAndRoleFlagsToCaptioningManagerSettings(context: Context): ParametersBuilder {
            delegate.setPreferredTextLanguageAndRoleFlagsToCaptioningManagerSettings(context)
            return this
        }

        override fun setPreferredTextLanguage(preferredTextLanguage: String?): ParametersBuilder {
            delegate.setPreferredTextLanguage(preferredTextLanguage)
            return this
        }

        override fun setPreferredTextLanguages(vararg preferredTextLanguages: String?): ParametersBuilder {
            delegate.setPreferredTextLanguages(*preferredTextLanguages)
            return this
        }

        override fun setPreferredTextRoleFlags(preferredTextRoleFlags: Int): ParametersBuilder {
            delegate.setPreferredTextRoleFlags(preferredTextRoleFlags)
            return this
        }

        override fun setIgnoredTextSelectionFlags(ignoredTextSelectionFlags: Int): ParametersBuilder {
            delegate.setIgnoredTextSelectionFlags(ignoredTextSelectionFlags)
            return this
        }

        override fun setSelectUndeterminedTextLanguage(selectUndeterminedTextLanguage: Boolean): ParametersBuilder {
            delegate.setSelectUndeterminedTextLanguage(selectUndeterminedTextLanguage)
            return this
        }

        @Deprecated("Use setIgnoredTextSelectionFlags.")
        fun setDisabledTextTrackSelectionFlags(disabledTextTrackSelectionFlags: Int): ParametersBuilder {
            delegate.setDisabledTextTrackSelectionFlags(disabledTextTrackSelectionFlags)
            return this
        }

        override fun setForceLowestBitrate(forceLowestBitrate: Boolean): ParametersBuilder {
            delegate.setForceLowestBitrate(forceLowestBitrate)
            return this
        }

        override fun setForceHighestSupportedBitrate(forceHighestSupportedBitrate: Boolean): ParametersBuilder {
            delegate.setForceHighestSupportedBitrate(forceHighestSupportedBitrate)
            return this
        }

        override fun addOverride(override: TrackSelectionOverride): ParametersBuilder {
            delegate.addOverride(override)
            return this
        }

        override fun clearOverride(mediaTrackGroup: TrackGroup): ParametersBuilder {
            delegate.clearOverride(mediaTrackGroup)
            return this
        }

        override fun setOverrideForType(override: TrackSelectionOverride): ParametersBuilder {
            delegate.setOverrideForType(override)
            return this
        }

        override fun clearOverridesOfType(trackType: Int): ParametersBuilder {
            delegate.clearOverridesOfType(trackType)
            return this
        }

        override fun clearOverrides(): ParametersBuilder {
            delegate.clearOverrides()
            return this
        }

        @Deprecated("Use setTrackTypeDisabled(int, boolean).")
        override fun setDisabledTrackTypes(disabledTrackTypes: Set<Int>?): ParametersBuilder {
            if (disabledTrackTypes != null) {
                delegate.setDisabledTrackTypes(disabledTrackTypes)
            }
            return this
        }

        override fun setTrackTypeDisabled(trackType: Int, disabled: Boolean): ParametersBuilder {
            delegate.setTrackTypeDisabled(trackType, disabled)
            return this
        }

        fun setExceedRendererCapabilitiesIfNecessary(exceedRendererCapabilitiesIfNecessary: Boolean): ParametersBuilder {
            delegate.setExceedRendererCapabilitiesIfNecessary(exceedRendererCapabilitiesIfNecessary)
            return this
        }

        fun setTunnelingEnabled(tunnelingEnabled: Boolean): ParametersBuilder {
            delegate.setTunnelingEnabled(tunnelingEnabled)
            return this
        }

        fun setAllowMultipleAdaptiveSelections(allowMultipleAdaptiveSelections: Boolean): ParametersBuilder {
            delegate.setAllowMultipleAdaptiveSelections(allowMultipleAdaptiveSelections)
            return this
        }

        fun setRendererDisabled(rendererIndex: Int, disabled: Boolean): ParametersBuilder {
            delegate.setRendererDisabled(rendererIndex, disabled)
            return this
        }

        @Deprecated("Use TrackSelectionParameters.Builder.addOverride.")
        fun setSelectionOverride(
            rendererIndex: Int,
            groups: TrackGroupArray,
            override: SelectionOverride?
        ): ParametersBuilder {
            delegate.setSelectionOverride(rendererIndex, groups, override)
            return this
        }

        @Deprecated("Use TrackSelectionParameters.Builder.clearOverride.")
        fun clearSelectionOverride(rendererIndex: Int, groups: TrackGroupArray): ParametersBuilder {
            delegate.clearSelectionOverride(rendererIndex, groups)
            return this
        }

        @Deprecated("Use TrackSelectionParameters.Builder.clearOverridesOfType.")
        fun clearSelectionOverrides(rendererIndex: Int): ParametersBuilder {
            delegate.clearSelectionOverrides(rendererIndex)
            return this
        }

        @Deprecated("Use TrackSelectionParameters.Builder.clearOverrides.")
        fun clearSelectionOverrides(): ParametersBuilder {
            delegate.clearSelectionOverrides()
            return this
        }

        override fun build(): Parameters {
            return delegate.build()
        }
    }

    class SelectionOverride @JvmOverloads constructor(
        @JvmField val groupIndex: Int,
        tracks: IntArray,
        @JvmField val type: Int = TrackSelection.TYPE_UNSET
    ) : Bundleable {

        @JvmField val tracks: IntArray = Arrays.copyOf(tracks, tracks.size)
        @JvmField val length: Int = tracks.size

        init {
            Arrays.sort(this.tracks)
        }

        fun containsTrack(track: Int): Boolean {
            for (overrideTrack in tracks) {
                if (overrideTrack == track) {
                    return true
                }
            }
            return false
        }

        override fun hashCode(): Int {
            val hash = 31 * groupIndex + Arrays.hashCode(tracks)
            return 31 * hash + type
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) {
                return true
            }
            if (other == null || javaClass != other.javaClass) {
                return false
            }
            val selectionOverrideOther = other as SelectionOverride
            return groupIndex == selectionOverrideOther.groupIndex &&
                Arrays.equals(tracks, selectionOverrideOther.tracks) &&
                type == selectionOverrideOther.type
        }

        override fun toBundle(): Bundle {
            val bundle = Bundle()
            bundle.putInt(keyForField(FIELD_GROUP_INDEX), groupIndex)
            bundle.putIntArray(keyForField(FIELD_TRACKS), tracks)
            bundle.putInt(keyForField(FIELD_TRACK_TYPE), type)
            return bundle
        }

        companion object {
            private const val FIELD_GROUP_INDEX = 0
            private const val FIELD_TRACKS = 1
            private const val FIELD_TRACK_TYPE = 2

            private fun keyForField(field: Int): String {
                return Integer.toString(field, Character.MAX_RADIX)
            }

            @JvmField
            val CREATOR: Bundleable.Creator<SelectionOverride> = Bundleable.Creator { bundle ->
                val groupIndex = bundle.getInt(keyForField(FIELD_GROUP_INDEX), -1)
                val tracks = bundle.getIntArray(keyForField(FIELD_TRACKS))
                val trackType = bundle.getInt(keyForField(FIELD_TRACK_TYPE), -1)
                Assertions.checkArgument(groupIndex >= 0 && trackType >= 0)
                Assertions.checkNotNull(tracks)
                SelectionOverride(groupIndex, tracks!!, trackType)
            }
        }
    }

    open class Parameters : TrackSelectionParameters, Bundleable {

        open class Builder : TrackSelectionParameters.Builder {

            // Video
            internal var exceedVideoConstraintsIfNecessary: Boolean = true
            internal var allowVideoMixedMimeTypeAdaptiveness: Boolean = false
            internal var allowVideoNonSeamlessAdaptiveness: Boolean = true
            internal var allowVideoMixedDecoderSupportAdaptiveness: Boolean = false

            // Audio
            internal var exceedAudioConstraintsIfNecessary: Boolean = true
            internal var allowAudioMixedMimeTypeAdaptiveness: Boolean = false
            internal var allowAudioMixedSampleRateAdaptiveness: Boolean = false
            internal var allowAudioMixedChannelCountAdaptiveness: Boolean = false
            internal var allowAudioMixedDecoderSupportAdaptiveness: Boolean = false
            internal var constrainAudioChannelCountToDeviceCapabilities: Boolean = true

            // General
            internal var exceedRendererCapabilitiesIfNecessary: Boolean = true
            internal var tunnelingEnabled: Boolean = false
            internal var allowMultipleAdaptiveSelections: Boolean = true

            // Overrides
            internal val selectionOverrides: SparseArray<Map<TrackGroupArray, SelectionOverride?>>
            internal val rendererDisabledFlags: SparseBooleanArray

            @Deprecated("Use Builder(Context) instead.")
            constructor() : super() {
                selectionOverrides = SparseArray()
                rendererDisabledFlags = SparseBooleanArray()
            }

            constructor(context: Context) : super(context) {
                selectionOverrides = SparseArray()
                rendererDisabledFlags = SparseBooleanArray()
            }

            internal constructor(initialValues: Parameters) : super(initialValues) {
                exceedVideoConstraintsIfNecessary = initialValues.exceedVideoConstraintsIfNecessary
                allowVideoMixedMimeTypeAdaptiveness = initialValues.allowVideoMixedMimeTypeAdaptiveness
                allowVideoNonSeamlessAdaptiveness = initialValues.allowVideoNonSeamlessAdaptiveness
                allowVideoMixedDecoderSupportAdaptiveness = initialValues.allowVideoMixedDecoderSupportAdaptiveness
                exceedAudioConstraintsIfNecessary = initialValues.exceedAudioConstraintsIfNecessary
                allowAudioMixedMimeTypeAdaptiveness = initialValues.allowAudioMixedMimeTypeAdaptiveness
                allowAudioMixedSampleRateAdaptiveness = initialValues.allowAudioMixedSampleRateAdaptiveness
                allowAudioMixedChannelCountAdaptiveness = initialValues.allowAudioMixedChannelCountAdaptiveness
                allowAudioMixedDecoderSupportAdaptiveness = initialValues.allowAudioMixedDecoderSupportAdaptiveness
                constrainAudioChannelCountToDeviceCapabilities = initialValues.constrainAudioChannelCountToDeviceCapabilities
                exceedRendererCapabilitiesIfNecessary = initialValues.exceedRendererCapabilitiesIfNecessary
                tunnelingEnabled = initialValues.tunnelingEnabled
                allowMultipleAdaptiveSelections = initialValues.allowMultipleAdaptiveSelections
                selectionOverrides = cloneSelectionOverrides(initialValues.selectionOverrides)
                rendererDisabledFlags = initialValues.rendererDisabledFlags.clone()
            }

            internal constructor(bundle: Bundle) : super(bundle) {
                val defaultValue = DEFAULT_WITHOUT_CONTEXT
                setExceedVideoConstraintsIfNecessary(
                    bundle.getBoolean(
                        keyForField(FIELD_EXCEED_VIDEO_CONSTRAINTS_IF_NECESSARY),
                        defaultValue.exceedVideoConstraintsIfNecessary
                    )
                )
                setAllowVideoMixedMimeTypeAdaptiveness(
                    bundle.getBoolean(
                        keyForField(FIELD_ALLOW_VIDEO_MIXED_MIME_TYPE_ADAPTIVENESS),
                        defaultValue.allowVideoMixedMimeTypeAdaptiveness
                    )
                )
                setAllowVideoNonSeamlessAdaptiveness(
                    bundle.getBoolean(
                        keyForField(FIELD_ALLOW_VIDEO_NON_SEAMLESS_ADAPTIVENESS),
                        defaultValue.allowVideoNonSeamlessAdaptiveness
                    )
                )
                setAllowVideoMixedDecoderSupportAdaptiveness(
                    bundle.getBoolean(
                        keyForField(FIELD_ALLOW_VIDEO_MIXED_DECODER_SUPPORT_ADAPTIVENESS),
                        defaultValue.allowVideoMixedDecoderSupportAdaptiveness
                    )
                )
                setExceedAudioConstraintsIfNecessary(
                    bundle.getBoolean(
                        keyForField(FIELD_EXCEED_AUDIO_CONSTRAINTS_IF_NCESSARY),
                        defaultValue.exceedAudioConstraintsIfNecessary
                    )
                )
                setAllowAudioMixedMimeTypeAdaptiveness(
                    bundle.getBoolean(
                        keyForField(FIELD_ALLOW_AUDIO_MIXED_MIME_TYPE_ADAPTIVENESS),
                        defaultValue.allowAudioMixedMimeTypeAdaptiveness
                    )
                )
                setAllowAudioMixedSampleRateAdaptiveness(
                    bundle.getBoolean(
                        keyForField(FIELD_ALLOW_AUDIO_MIXED_SAMPLE_RATE_ADAPTIVENESS),
                        defaultValue.allowAudioMixedSampleRateAdaptiveness
                    )
                )
                setAllowAudioMixedChannelCountAdaptiveness(
                    bundle.getBoolean(
                        keyForField(FIELD_ALLOW_AUDIO_MIXED_CHANNEL_COUNT_ADAPTIVENESS),
                        defaultValue.allowAudioMixedChannelCountAdaptiveness
                    )
                )
                setAllowAudioMixedDecoderSupportAdaptiveness(
                    bundle.getBoolean(
                        keyForField(FIELD_ALLOW_AUDIO_MIXED_DECODER_SUPPORT_ADAPTIVENESS),
                        defaultValue.allowAudioMixedDecoderSupportAdaptiveness
                    )
                )
                setConstrainAudioChannelCountToDeviceCapabilities(
                    bundle.getBoolean(
                        keyForField(FIELD_CONSTRAIN_AUDIO_CHANNEL_COUNT_TO_DEVICE_CAPABILITIES),
                        defaultValue.constrainAudioChannelCountToDeviceCapabilities
                    )
                )
                setExceedRendererCapabilitiesIfNecessary(
                    bundle.getBoolean(
                        keyForField(FIELD_EXCEED_RENDERER_CAPABILITIES_IF_NECESSARY),
                        defaultValue.exceedRendererCapabilitiesIfNecessary
                    )
                )
                setTunnelingEnabled(
                    bundle.getBoolean(
                        keyForField(FIELD_TUNNELING_ENABLED),
                        defaultValue.tunnelingEnabled
                    )
                )
                setAllowMultipleAdaptiveSelections(
                    bundle.getBoolean(
                        keyForField(FIELD_ALLOW_MULTIPLE_ADAPTIVE_SELECTIONS),
                        defaultValue.allowMultipleAdaptiveSelections
                    )
                )
                selectionOverrides = SparseArray()
                setSelectionOverridesFromBundle(bundle)
                rendererDisabledFlags =
                    makeSparseBooleanArrayFromTrueKeys(
                        bundle.getIntArray(keyForField(FIELD_RENDERER_DISABLED_INDICES))
                    )
            }

            public override fun set(parameters: TrackSelectionParameters): Builder {
                super.set(parameters)
                return this
            }

            override fun setMaxVideoSizeSd(): Builder {
                super.setMaxVideoSizeSd()
                return this
            }

            override fun clearVideoSizeConstraints(): Builder {
                super.clearVideoSizeConstraints()
                return this
            }

            override fun setMaxVideoSize(maxVideoWidth: Int, maxVideoHeight: Int): Builder {
                super.setMaxVideoSize(maxVideoWidth, maxVideoHeight)
                return this
            }

            override fun setMaxVideoFrameRate(maxVideoFrameRate: Int): Builder {
                super.setMaxVideoFrameRate(maxVideoFrameRate)
                return this
            }

            override fun setMaxVideoBitrate(maxVideoBitrate: Int): Builder {
                super.setMaxVideoBitrate(maxVideoBitrate)
                return this
            }

            override fun setMinVideoSize(minVideoWidth: Int, minVideoHeight: Int): Builder {
                super.setMinVideoSize(minVideoWidth, minVideoHeight)
                return this
            }

            override fun setMinVideoFrameRate(minVideoFrameRate: Int): Builder {
                super.setMinVideoFrameRate(minVideoFrameRate)
                return this
            }

            override fun setMinVideoBitrate(minVideoBitrate: Int): Builder {
                super.setMinVideoBitrate(minVideoBitrate)
                return this
            }

            fun setExceedVideoConstraintsIfNecessary(exceedVideoConstraintsIfNecessary: Boolean): Builder {
                this.exceedVideoConstraintsIfNecessary = exceedVideoConstraintsIfNecessary
                return this
            }

            fun setAllowVideoMixedMimeTypeAdaptiveness(allowVideoMixedMimeTypeAdaptiveness: Boolean): Builder {
                this.allowVideoMixedMimeTypeAdaptiveness = allowVideoMixedMimeTypeAdaptiveness
                return this
            }

            fun setAllowVideoNonSeamlessAdaptiveness(allowVideoNonSeamlessAdaptiveness: Boolean): Builder {
                this.allowVideoNonSeamlessAdaptiveness = allowVideoNonSeamlessAdaptiveness
                return this
            }

            fun setAllowVideoMixedDecoderSupportAdaptiveness(allowVideoMixedDecoderSupportAdaptiveness: Boolean): Builder {
                this.allowVideoMixedDecoderSupportAdaptiveness = allowVideoMixedDecoderSupportAdaptiveness
                return this
            }

            override fun setViewportSizeToPhysicalDisplaySize(context: Context, viewportOrientationMayChange: Boolean): Builder {
                super.setViewportSizeToPhysicalDisplaySize(context, viewportOrientationMayChange)
                return this
            }

            override fun clearViewportSizeConstraints(): Builder {
                super.clearViewportSizeConstraints()
                return this
            }

            override fun setViewportSize(viewportWidth: Int, viewportHeight: Int, viewportOrientationMayChange: Boolean): Builder {
                super.setViewportSize(viewportWidth, viewportHeight, viewportOrientationMayChange)
                return this
            }

            override fun setPreferredVideoMimeType(mimeType: String?): Builder {
                super.setPreferredVideoMimeType(mimeType)
                return this
            }

            override fun setPreferredVideoMimeTypes(vararg mimeTypes: String?): Builder {
                super.setPreferredVideoMimeTypes(*mimeTypes)
                return this
            }

            override fun setPreferredVideoRoleFlags(preferredVideoRoleFlags: Int): Builder {
                super.setPreferredVideoRoleFlags(preferredVideoRoleFlags)
                return this
            }

            override fun setPreferredAudioLanguage(preferredAudioLanguage: String?): Builder {
                super.setPreferredAudioLanguage(preferredAudioLanguage)
                return this
            }

            override fun setPreferredAudioLanguages(vararg preferredAudioLanguages: String?): Builder {
                super.setPreferredAudioLanguages(*preferredAudioLanguages)
                return this
            }

            override fun setPreferredAudioRoleFlags(preferredAudioRoleFlags: Int): Builder {
                super.setPreferredAudioRoleFlags(preferredAudioRoleFlags)
                return this
            }

            override fun setMaxAudioChannelCount(maxAudioChannelCount: Int): Builder {
                super.setMaxAudioChannelCount(maxAudioChannelCount)
                return this
            }

            override fun setMaxAudioBitrate(maxAudioBitrate: Int): Builder {
                super.setMaxAudioBitrate(maxAudioBitrate)
                return this
            }

            fun setExceedAudioConstraintsIfNecessary(exceedAudioConstraintsIfNecessary: Boolean): Builder {
                this.exceedAudioConstraintsIfNecessary = exceedAudioConstraintsIfNecessary
                return this
            }

            fun setAllowAudioMixedMimeTypeAdaptiveness(allowAudioMixedMimeTypeAdaptiveness: Boolean): Builder {
                this.allowAudioMixedMimeTypeAdaptiveness = allowAudioMixedMimeTypeAdaptiveness
                return this
            }

            fun setAllowAudioMixedSampleRateAdaptiveness(allowAudioMixedSampleRateAdaptiveness: Boolean): Builder {
                this.allowAudioMixedSampleRateAdaptiveness = allowAudioMixedSampleRateAdaptiveness
                return this
            }

            fun setAllowAudioMixedChannelCountAdaptiveness(allowAudioMixedChannelCountAdaptiveness: Boolean): Builder {
                this.allowAudioMixedChannelCountAdaptiveness = allowAudioMixedChannelCountAdaptiveness
                return this
            }

            fun setAllowAudioMixedDecoderSupportAdaptiveness(allowAudioMixedDecoderSupportAdaptiveness: Boolean): Builder {
                this.allowAudioMixedDecoderSupportAdaptiveness = allowAudioMixedDecoderSupportAdaptiveness
                return this
            }

            override fun setPreferredAudioMimeType(mimeType: String?): Builder {
                super.setPreferredAudioMimeType(mimeType)
                return this
            }

            override fun setPreferredAudioMimeTypes(vararg mimeTypes: String?): Builder {
                super.setPreferredAudioMimeTypes(*mimeTypes)
                return this
            }

            fun setConstrainAudioChannelCountToDeviceCapabilities(enabled: Boolean): Builder {
                constrainAudioChannelCountToDeviceCapabilities = enabled
                return this
            }

            override fun setPreferredTextLanguageAndRoleFlagsToCaptioningManagerSettings(context: Context): Builder {
                super.setPreferredTextLanguageAndRoleFlagsToCaptioningManagerSettings(context)
                return this
            }

            override fun setPreferredTextLanguage(preferredTextLanguage: String?): Builder {
                super.setPreferredTextLanguage(preferredTextLanguage)
                return this
            }

            override fun setPreferredTextLanguages(vararg preferredTextLanguages: String?): Builder {
                super.setPreferredTextLanguages(*preferredTextLanguages)
                return this
            }

            override fun setPreferredTextRoleFlags(preferredTextRoleFlags: Int): Builder {
                super.setPreferredTextRoleFlags(preferredTextRoleFlags)
                return this
            }

            override fun setIgnoredTextSelectionFlags(ignoredTextSelectionFlags: Int): Builder {
                super.setIgnoredTextSelectionFlags(ignoredTextSelectionFlags)
                return this
            }

            override fun setSelectUndeterminedTextLanguage(selectUndeterminedTextLanguage: Boolean): Builder {
                super.setSelectUndeterminedTextLanguage(selectUndeterminedTextLanguage)
                return this
            }

            @Deprecated("Use setIgnoredTextSelectionFlags.")
            fun setDisabledTextTrackSelectionFlags(disabledTextTrackSelectionFlags: Int): Builder {
                return setIgnoredTextSelectionFlags(disabledTextTrackSelectionFlags)
            }

            override fun setForceLowestBitrate(forceLowestBitrate: Boolean): Builder {
                super.setForceLowestBitrate(forceLowestBitrate)
                return this
            }

            override fun setForceHighestSupportedBitrate(forceHighestSupportedBitrate: Boolean): Builder {
                super.setForceHighestSupportedBitrate(forceHighestSupportedBitrate)
                return this
            }

            override fun addOverride(override: TrackSelectionOverride): Builder {
                super.addOverride(override)
                return this
            }

            override fun clearOverride(mediaTrackGroup: TrackGroup): Builder {
                super.clearOverride(mediaTrackGroup)
                return this
            }

            override fun setOverrideForType(override: TrackSelectionOverride): Builder {
                super.setOverrideForType(override)
                return this
            }

            override fun clearOverridesOfType(trackType: Int): Builder {
                super.clearOverridesOfType(trackType)
                return this
            }

            override fun clearOverrides(): Builder {
                super.clearOverrides()
                return this
            }

            @Deprecated("Use setTrackTypeDisabled(int, boolean).")
            override fun setDisabledTrackTypes(disabledTrackTypes: Set<Int>?): Builder {
                if (disabledTrackTypes != null) {
                    super.setDisabledTrackTypes(disabledTrackTypes)
                }
                return this
            }

            override fun setTrackTypeDisabled(trackType: Int, disabled: Boolean): Builder {
                super.setTrackTypeDisabled(trackType, disabled)
                return this
            }

            fun setExceedRendererCapabilitiesIfNecessary(exceedRendererCapabilitiesIfNecessary: Boolean): Builder {
                this.exceedRendererCapabilitiesIfNecessary = exceedRendererCapabilitiesIfNecessary
                return this
            }

            fun setTunnelingEnabled(tunnelingEnabled: Boolean): Builder {
                this.tunnelingEnabled = tunnelingEnabled
                return this
            }

            fun setAllowMultipleAdaptiveSelections(allowMultipleAdaptiveSelections: Boolean): Builder {
                this.allowMultipleAdaptiveSelections = allowMultipleAdaptiveSelections
                return this
            }

            fun setRendererDisabled(rendererIndex: Int, disabled: Boolean): Builder {
                if (rendererDisabledFlags.get(rendererIndex) == disabled) {
                    return this
                }
                if (disabled) {
                    rendererDisabledFlags.put(rendererIndex, true)
                } else {
                    rendererDisabledFlags.delete(rendererIndex)
                }
                return this
            }

            @Deprecated("Use TrackSelectionParameters.Builder.addOverride.")
            fun setSelectionOverride(
                rendererIndex: Int,
                groups: TrackGroupArray,
                override: SelectionOverride?
            ): Builder {
                var overrides = selectionOverrides.get(rendererIndex)
                if (overrides == null) {
                    overrides = HashMap()
                    selectionOverrides.put(rendererIndex, overrides)
                }
                if (overrides.containsKey(groups) && Util.areEqual(overrides[groups], override)) {
                    return this
                }
                (overrides as MutableMap<TrackGroupArray, SelectionOverride?>)[groups] = override
                return this
            }

            @Deprecated("Use TrackSelectionParameters.Builder.clearOverride.")
            fun clearSelectionOverride(rendererIndex: Int, groups: TrackGroupArray): Builder {
                val overrides = selectionOverrides.get(rendererIndex)
                if (overrides == null || !overrides.containsKey(groups)) {
                    return this
                }
                (overrides as MutableMap<TrackGroupArray, SelectionOverride?>).remove(groups)
                if (overrides.isEmpty()) {
                    selectionOverrides.remove(rendererIndex)
                }
                return this
            }

            @Deprecated("Use TrackSelectionParameters.Builder.clearOverridesOfType.")
            fun clearSelectionOverrides(rendererIndex: Int): Builder {
                val overrides = selectionOverrides.get(rendererIndex)
                if (overrides == null || overrides.isEmpty()) {
                    return this
                }
                selectionOverrides.remove(rendererIndex)
                return this
            }

            @Deprecated("Use TrackSelectionParameters.Builder.clearOverrides.")
            fun clearSelectionOverrides(): Builder {
                if (selectionOverrides.size() == 0) {
                    return this
                }
                selectionOverrides.clear()
                return this
            }

            override fun build(): Parameters {
                return Parameters(this)
            }

            private companion object {
                private fun cloneSelectionOverrides(
                    selectionOverrides: SparseArray<Map<TrackGroupArray, SelectionOverride?>>
                ): SparseArray<Map<TrackGroupArray, SelectionOverride?>> {
                    val clone = SparseArray<Map<TrackGroupArray, SelectionOverride?>>()
                    for (i in 0 until selectionOverrides.size()) {
                        clone.put(selectionOverrides.keyAt(i), HashMap(selectionOverrides.valueAt(i)))
                    }
                    return clone
                }
            }

            private fun setSelectionOverridesFromBundle(bundle: Bundle) {
                val rendererIndices =
                    bundle.getIntArray(keyForField(FIELD_SELECTION_OVERRIDES_RENDERER_INDICES))
                @Suppress("DEPRECATION")
                val trackGroupArrayBundles =
                    bundle.getParcelableArrayList<Bundle>(
                        keyForField(FIELD_SELECTION_OVERRIDES_TRACK_GROUP_ARRAYS)
                    )
                val trackGroupArrays =
                    if (trackGroupArrayBundles == null) {
                        ImmutableList.of()
                    } else {
                        BundleableUtil.fromBundleList(TrackGroupArray.CREATOR, trackGroupArrayBundles)
                    }
                @Suppress("DEPRECATION")
                val selectionOverrideBundles =
                    bundle.getSparseParcelableArray<Bundle>(keyForField(FIELD_SELECTION_OVERRIDES))
                val selectionOverrides =
                    if (selectionOverrideBundles == null) {
                        SparseArray<SelectionOverride>()
                    } else {
                        BundleableUtil.fromBundleSparseArray(
                            SelectionOverride.CREATOR, selectionOverrideBundles
                        )
                    }

                if (rendererIndices == null || rendererIndices.size != trackGroupArrays.size) {
                    return
                }
                for (i in rendererIndices.indices) {
                    val rendererIndex = rendererIndices[i]
                    val groups = trackGroupArrays[i]
                    val selectionOverride = selectionOverrides.get(i)
                    setSelectionOverride(rendererIndex, groups, selectionOverride)
                }
            }

            private fun makeSparseBooleanArrayFromTrueKeys(trueKeys: IntArray?): SparseBooleanArray {
                if (trueKeys == null) {
                    return SparseBooleanArray()
                }
                val sparseBooleanArray = SparseBooleanArray(trueKeys.size)
                for (trueKey in trueKeys) {
                    sparseBooleanArray.append(trueKey, true)
                }
                return sparseBooleanArray
            }
        }

        @JvmField val exceedVideoConstraintsIfNecessary: Boolean
        @JvmField val allowVideoMixedMimeTypeAdaptiveness: Boolean
        @JvmField val allowVideoNonSeamlessAdaptiveness: Boolean
        @JvmField val allowVideoMixedDecoderSupportAdaptiveness: Boolean

        @JvmField val exceedAudioConstraintsIfNecessary: Boolean
        @JvmField val allowAudioMixedMimeTypeAdaptiveness: Boolean
        @JvmField val allowAudioMixedSampleRateAdaptiveness: Boolean
        @JvmField val allowAudioMixedChannelCountAdaptiveness: Boolean
        @JvmField val allowAudioMixedDecoderSupportAdaptiveness: Boolean
        @JvmField val constrainAudioChannelCountToDeviceCapabilities: Boolean

        @JvmField val exceedRendererCapabilitiesIfNecessary: Boolean
        @JvmField val tunnelingEnabled: Boolean
        @JvmField val allowMultipleAdaptiveSelections: Boolean

        internal val selectionOverrides: SparseArray<Map<TrackGroupArray, SelectionOverride?>>
        internal val rendererDisabledFlags: SparseBooleanArray

        protected constructor(builder: Builder) : super(builder) {
            exceedVideoConstraintsIfNecessary = builder.exceedVideoConstraintsIfNecessary
            allowVideoMixedMimeTypeAdaptiveness = builder.allowVideoMixedMimeTypeAdaptiveness
            allowVideoNonSeamlessAdaptiveness = builder.allowVideoNonSeamlessAdaptiveness
            allowVideoMixedDecoderSupportAdaptiveness = builder.allowVideoMixedDecoderSupportAdaptiveness
            exceedAudioConstraintsIfNecessary = builder.exceedAudioConstraintsIfNecessary
            allowAudioMixedMimeTypeAdaptiveness = builder.allowAudioMixedMimeTypeAdaptiveness
            allowAudioMixedSampleRateAdaptiveness = builder.allowAudioMixedSampleRateAdaptiveness
            allowAudioMixedChannelCountAdaptiveness = builder.allowAudioMixedChannelCountAdaptiveness
            allowAudioMixedDecoderSupportAdaptiveness = builder.allowAudioMixedDecoderSupportAdaptiveness
            constrainAudioChannelCountToDeviceCapabilities = builder.constrainAudioChannelCountToDeviceCapabilities
            exceedRendererCapabilitiesIfNecessary = builder.exceedRendererCapabilitiesIfNecessary
            tunnelingEnabled = builder.tunnelingEnabled
            allowMultipleAdaptiveSelections = builder.allowMultipleAdaptiveSelections
            selectionOverrides = builder.selectionOverrides
            rendererDisabledFlags = builder.rendererDisabledFlags
        }

        fun getRendererDisabled(rendererIndex: Int): Boolean {
            return rendererDisabledFlags.get(rendererIndex)
        }

        @Deprecated("Only works to retrieve overrides set with setSelectionOverride.")
        fun hasSelectionOverride(rendererIndex: Int, groups: TrackGroupArray): Boolean {
            val overrides = selectionOverrides.get(rendererIndex)
            return overrides != null && overrides.containsKey(groups)
        }

        @Deprecated("Only works to retrieve overrides set with setSelectionOverride.")
        fun getSelectionOverride(rendererIndex: Int, groups: TrackGroupArray): SelectionOverride? {
            val overrides = selectionOverrides.get(rendererIndex)
            return overrides?.get(groups)
        }

        override fun buildUpon(): Builder {
            return Builder(this)
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) {
                return true
            }
            if (other == null || javaClass != other.javaClass) {
                return false
            }
            val that = other as Parameters
            return super.equals(that) &&
                exceedVideoConstraintsIfNecessary == that.exceedVideoConstraintsIfNecessary &&
                allowVideoMixedMimeTypeAdaptiveness == that.allowVideoMixedMimeTypeAdaptiveness &&
                allowVideoNonSeamlessAdaptiveness == that.allowVideoNonSeamlessAdaptiveness &&
                allowVideoMixedDecoderSupportAdaptiveness == that.allowVideoMixedDecoderSupportAdaptiveness &&
                exceedAudioConstraintsIfNecessary == that.exceedAudioConstraintsIfNecessary &&
                allowAudioMixedMimeTypeAdaptiveness == that.allowAudioMixedMimeTypeAdaptiveness &&
                allowAudioMixedSampleRateAdaptiveness == that.allowAudioMixedSampleRateAdaptiveness &&
                allowAudioMixedChannelCountAdaptiveness == that.allowAudioMixedChannelCountAdaptiveness &&
                allowAudioMixedDecoderSupportAdaptiveness == that.allowAudioMixedDecoderSupportAdaptiveness &&
                constrainAudioChannelCountToDeviceCapabilities == that.constrainAudioChannelCountToDeviceCapabilities &&
                exceedRendererCapabilitiesIfNecessary == that.exceedRendererCapabilitiesIfNecessary &&
                tunnelingEnabled == that.tunnelingEnabled &&
                allowMultipleAdaptiveSelections == that.allowMultipleAdaptiveSelections &&
                areRendererDisabledFlagsEqual(rendererDisabledFlags, that.rendererDisabledFlags) &&
                areSelectionOverridesEqual(selectionOverrides, that.selectionOverrides)
        }

        override fun hashCode(): Int {
            var result = 1
            result = 31 * result + super.hashCode()
            result = 31 * result + if (exceedVideoConstraintsIfNecessary) 1 else 0
            result = 31 * result + if (allowVideoMixedMimeTypeAdaptiveness) 1 else 0
            result = 31 * result + if (allowVideoNonSeamlessAdaptiveness) 1 else 0
            result = 31 * result + if (allowVideoMixedDecoderSupportAdaptiveness) 1 else 0
            result = 31 * result + if (exceedAudioConstraintsIfNecessary) 1 else 0
            result = 31 * result + if (allowAudioMixedMimeTypeAdaptiveness) 1 else 0
            result = 31 * result + if (allowAudioMixedSampleRateAdaptiveness) 1 else 0
            result = 31 * result + if (allowAudioMixedChannelCountAdaptiveness) 1 else 0
            result = 31 * result + if (allowAudioMixedDecoderSupportAdaptiveness) 1 else 0
            result = 31 * result + if (constrainAudioChannelCountToDeviceCapabilities) 1 else 0
            result = 31 * result + if (exceedRendererCapabilitiesIfNecessary) 1 else 0
            result = 31 * result + if (tunnelingEnabled) 1 else 0
            result = 31 * result + if (allowMultipleAdaptiveSelections) 1 else 0
            return result
        }

        companion object {
            private val FIELD_EXCEED_VIDEO_CONSTRAINTS_IF_NECESSARY = FIELD_CUSTOM_ID_BASE
            private val FIELD_ALLOW_VIDEO_MIXED_MIME_TYPE_ADAPTIVENESS = FIELD_CUSTOM_ID_BASE + 1
            private val FIELD_ALLOW_VIDEO_NON_SEAMLESS_ADAPTIVENESS = FIELD_CUSTOM_ID_BASE + 2
            private val FIELD_EXCEED_AUDIO_CONSTRAINTS_IF_NCESSARY = FIELD_CUSTOM_ID_BASE + 3
            private val FIELD_ALLOW_AUDIO_MIXED_MIME_TYPE_ADAPTIVENESS = FIELD_CUSTOM_ID_BASE + 4
            private val FIELD_ALLOW_AUDIO_MIXED_SAMPLE_RATE_ADAPTIVENESS = FIELD_CUSTOM_ID_BASE + 5
            private val FIELD_ALLOW_AUDIO_MIXED_CHANNEL_COUNT_ADAPTIVENESS = FIELD_CUSTOM_ID_BASE + 6
            private val FIELD_EXCEED_RENDERER_CAPABILITIES_IF_NECESSARY = FIELD_CUSTOM_ID_BASE + 7
            private val FIELD_TUNNELING_ENABLED = FIELD_CUSTOM_ID_BASE + 8
            private val FIELD_ALLOW_MULTIPLE_ADAPTIVE_SELECTIONS = FIELD_CUSTOM_ID_BASE + 9
            private val FIELD_SELECTION_OVERRIDES_RENDERER_INDICES = FIELD_CUSTOM_ID_BASE + 10
            private val FIELD_SELECTION_OVERRIDES_TRACK_GROUP_ARRAYS = FIELD_CUSTOM_ID_BASE + 11
            private val FIELD_SELECTION_OVERRIDES = FIELD_CUSTOM_ID_BASE + 12
            private val FIELD_RENDERER_DISABLED_INDICES = FIELD_CUSTOM_ID_BASE + 13
            private val FIELD_ALLOW_VIDEO_MIXED_DECODER_SUPPORT_ADAPTIVENESS = FIELD_CUSTOM_ID_BASE + 14
            private val FIELD_ALLOW_AUDIO_MIXED_DECODER_SUPPORT_ADAPTIVENESS = FIELD_CUSTOM_ID_BASE + 15
            private val FIELD_CONSTRAIN_AUDIO_CHANNEL_COUNT_TO_DEVICE_CAPABILITIES = FIELD_CUSTOM_ID_BASE + 16

            @JvmField val DEFAULT_WITHOUT_CONTEXT: Parameters = Builder().build()
            @Deprecated("Use getDefaults(Context) instead.")
            @JvmField val DEFAULT: Parameters = DEFAULT_WITHOUT_CONTEXT

            @JvmStatic
            fun getDefaults(context: Context): Parameters {
                return Builder(context).build()
            }

            @JvmField
            val CREATOR: Bundleable.Creator<Parameters> = Bundleable.Creator { bundle ->
                Builder(bundle).build()
            }

            private fun putSelectionOverridesToBundle(
                bundle: Bundle,
                selectionOverrides: SparseArray<Map<TrackGroupArray, SelectionOverride?>>
            ) {
                val rendererIndices = ArrayList<Int>()
                val trackGroupArrays = ArrayList<TrackGroupArray>()
                val selections = SparseArray<SelectionOverride>()

                for (i in 0 until selectionOverrides.size()) {
                    val rendererIndex = selectionOverrides.keyAt(i)
                    for ((key, selection) in selectionOverrides.valueAt(i)) {
                        if (selection != null) {
                            selections.put(trackGroupArrays.size, selection)
                        }
                        trackGroupArrays.add(key)
                        rendererIndices.add(rendererIndex)
                    }
                }
                bundle.putIntArray(
                    keyForField(FIELD_SELECTION_OVERRIDES_RENDERER_INDICES), Ints.toArray(rendererIndices)
                )
                bundle.putParcelableArrayList(
                    keyForField(FIELD_SELECTION_OVERRIDES_TRACK_GROUP_ARRAYS),
                    BundleableUtil.toBundleArrayList(trackGroupArrays)
                )
                bundle.putSparseParcelableArray(
                    keyForField(FIELD_SELECTION_OVERRIDES), BundleableUtil.toBundleSparseArray(selections)
                )
            }

            private fun getKeysFromSparseBooleanArray(sparseBooleanArray: SparseBooleanArray): IntArray {
                val keys = IntArray(sparseBooleanArray.size())
                for (i in 0 until sparseBooleanArray.size()) {
                    keys[i] = sparseBooleanArray.keyAt(i)
                }
                return keys
            }

            private fun areRendererDisabledFlagsEqual(
                first: SparseBooleanArray,
                second: SparseBooleanArray
            ): Boolean {
                val firstSize = first.size()
                if (second.size() != firstSize) {
                    return false
                }
                for (indexInFirst in 0 until firstSize) {
                    if (second.indexOfKey(first.keyAt(indexInFirst)) < 0) {
                        return false
                    }
                }
                return true
            }

            private fun areSelectionOverridesEqual(
                first: SparseArray<Map<TrackGroupArray, SelectionOverride?>>,
                second: SparseArray<Map<TrackGroupArray, SelectionOverride?>>
            ): Boolean {
                val firstSize = first.size()
                if (second.size() != firstSize) {
                    return false
                }
                for (indexInFirst in 0 until firstSize) {
                    val indexInSecond = second.indexOfKey(first.keyAt(indexInFirst))
                    if (indexInSecond < 0 ||
                        !areSelectionOverridesEqual(
                            first.valueAt(indexInFirst), second.valueAt(indexInSecond)
                        )
                    ) {
                        return false
                    }
                }
                return true
            }

            private fun areSelectionOverridesEqual(
                first: Map<TrackGroupArray, SelectionOverride?>,
                second: Map<TrackGroupArray, SelectionOverride?>
            ): Boolean {
                val firstSize = first.size
                if (second.size != firstSize) {
                    return false
                }
                for ((key, value) in first) {
                    if (!second.containsKey(key) || !Util.areEqual(value, second[key])) {
                        return false
                    }
                }
                return true
            }
        }

        override fun toBundle(): Bundle {
            val bundle = super.toBundle()
            bundle.putBoolean(keyForField(FIELD_EXCEED_VIDEO_CONSTRAINTS_IF_NECESSARY), exceedVideoConstraintsIfNecessary)
            bundle.putBoolean(keyForField(FIELD_ALLOW_VIDEO_MIXED_MIME_TYPE_ADAPTIVENESS), allowVideoMixedMimeTypeAdaptiveness)
            bundle.putBoolean(keyForField(FIELD_ALLOW_VIDEO_NON_SEAMLESS_ADAPTIVENESS), allowVideoNonSeamlessAdaptiveness)
            bundle.putBoolean(keyForField(FIELD_ALLOW_VIDEO_MIXED_DECODER_SUPPORT_ADAPTIVENESS), allowVideoMixedDecoderSupportAdaptiveness)
            bundle.putBoolean(keyForField(FIELD_EXCEED_AUDIO_CONSTRAINTS_IF_NCESSARY), exceedAudioConstraintsIfNecessary)
            bundle.putBoolean(keyForField(FIELD_ALLOW_AUDIO_MIXED_MIME_TYPE_ADAPTIVENESS), allowAudioMixedMimeTypeAdaptiveness)
            bundle.putBoolean(keyForField(FIELD_ALLOW_AUDIO_MIXED_SAMPLE_RATE_ADAPTIVENESS), allowAudioMixedSampleRateAdaptiveness)
            bundle.putBoolean(keyForField(FIELD_ALLOW_AUDIO_MIXED_CHANNEL_COUNT_ADAPTIVENESS), allowAudioMixedChannelCountAdaptiveness)
            bundle.putBoolean(keyForField(FIELD_ALLOW_AUDIO_MIXED_DECODER_SUPPORT_ADAPTIVENESS), allowAudioMixedDecoderSupportAdaptiveness)
            bundle.putBoolean(keyForField(FIELD_CONSTRAIN_AUDIO_CHANNEL_COUNT_TO_DEVICE_CAPABILITIES), constrainAudioChannelCountToDeviceCapabilities)
            bundle.putBoolean(keyForField(FIELD_EXCEED_RENDERER_CAPABILITIES_IF_NECESSARY), exceedRendererCapabilitiesIfNecessary)
            bundle.putBoolean(keyForField(FIELD_TUNNELING_ENABLED), tunnelingEnabled)
            bundle.putBoolean(keyForField(FIELD_ALLOW_MULTIPLE_ADAPTIVE_SELECTIONS), allowMultipleAdaptiveSelections)

            putSelectionOverridesToBundle(bundle, selectionOverrides)
            bundle.putIntArray(keyForField(FIELD_RENDERER_DISABLED_INDICES), getKeysFromSparseBooleanArray(rendererDisabledFlags))
            return bundle
        }
    }

    private abstract class TrackInfo<T : TrackInfo<T>>(
        @JvmField val rendererIndex: Int,
        @JvmField val trackGroup: TrackGroup,
        @JvmField val trackIndex: Int
    ) {
        fun interface Factory<T : TrackInfo<T>> {
            fun create(rendererIndex: Int, trackGroup: TrackGroup, formatSupports: IntArray): List<T>
        }

        @JvmField val format: Format = trackGroup.getFormat(trackIndex)

        abstract fun getSelectionEligibility(): Int
        abstract fun isCompatibleForAdaptationWith(otherTrack: T): Boolean
    }

    private class VideoTrackInfo(
        rendererIndex: Int,
        trackGroup: TrackGroup,
        trackIndex: Int,
        private val parameters: Parameters,
        formatSupport: Int,
        mixedMimeTypeAdaptationSupport: Int,
        isSuitableForViewport: Boolean
    ) : TrackInfo<VideoTrackInfo>(rendererIndex, trackGroup, trackIndex) {

        companion object {
            fun createForTrackGroup(
                rendererIndex: Int,
                trackGroup: TrackGroup,
                params: Parameters,
                formatSupport: IntArray,
                mixedMimeTypeAdaptionSupport: Int
            ): ImmutableList<VideoTrackInfo> {
                val maxPixelsToRetainForViewport =
                    getMaxVideoPixelsToRetainForViewport(
                        trackGroup,
                        params.viewportWidth,
                        params.viewportHeight,
                        params.viewportOrientationMayChange
                    )
                val listBuilder = ImmutableList.builder<VideoTrackInfo>()
                for (i in 0 until trackGroup.length) {
                    val pixelCount = trackGroup.getFormat(i).pixelCount
                    val isSuitableForViewport =
                        maxPixelsToRetainForViewport == Int.MAX_VALUE ||
                            (pixelCount != Format.NO_VALUE && pixelCount <= maxPixelsToRetainForViewport)
                    listBuilder.add(
                        VideoTrackInfo(
                            rendererIndex,
                            trackGroup,
                            /* trackIndex= */ i,
                            params,
                            formatSupport[i],
                            mixedMimeTypeAdaptionSupport,
                            isSuitableForViewport
                        )
                    )
                }
                return listBuilder.build()
            }

            fun compareSelections(infos1: List<VideoTrackInfo>, infos2: List<VideoTrackInfo>): Int {
                return ComparisonChain.start()
                    .compare(
                        max(infos1, VideoTrackInfo::compareNonQualityPreferences),
                        max(infos2, VideoTrackInfo::compareNonQualityPreferences),
                        VideoTrackInfo::compareNonQualityPreferences
                    )
                    .compare(infos1.size, infos2.size)
                    .compare(
                        max(infos1, VideoTrackInfo::compareQualityPreferences),
                        max(infos2, VideoTrackInfo::compareQualityPreferences),
                        VideoTrackInfo::compareQualityPreferences
                    )
                    .result()
            }

            private fun compareNonQualityPreferences(info1: VideoTrackInfo, info2: VideoTrackInfo): Int {
                var chain =
                    ComparisonChain.start()
                        .compareFalseFirst(info1.isWithinRendererCapabilities, info2.isWithinRendererCapabilities)
                        .compare(info1.preferredRoleFlagsScore, info2.preferredRoleFlagsScore)
                        .compareFalseFirst(info1.hasMainOrNoRoleFlag, info2.hasMainOrNoRoleFlag)
                        .compareFalseFirst(info1.isWithinMaxConstraints, info2.isWithinMaxConstraints)
                        .compareFalseFirst(info1.isWithinMinConstraints, info2.isWithinMinConstraints)
                        .compare(
                            info1.preferredMimeTypeMatchIndex,
                            info2.preferredMimeTypeMatchIndex,
                            Ordering.natural<Comparable<*>>().reverse()
                        )
                        .compareFalseFirst(info1.usesPrimaryDecoder, info2.usesPrimaryDecoder)
                        .compareFalseFirst(info1.usesHardwareAcceleration, info2.usesHardwareAcceleration)
                if (info1.usesPrimaryDecoder && info1.usesHardwareAcceleration) {
                    chain = chain.compare(info1.codecPreferenceScore, info2.codecPreferenceScore)
                }
                return chain.result()
            }

            private fun compareQualityPreferences(info1: VideoTrackInfo, info2: VideoTrackInfo): Int {
                val qualityOrdering =
                    if (info1.isWithinMaxConstraints && info1.isWithinRendererCapabilities) {
                        FORMAT_VALUE_ORDERING
                    } else {
                        FORMAT_VALUE_ORDERING.reverse()
                    }
                return ComparisonChain.start()
                    .compare(
                        info1.bitrate,
                        info2.bitrate,
                        if (info1.parameters.forceLowestBitrate) FORMAT_VALUE_ORDERING.reverse() else NO_ORDER
                    )
                    .compare(info1.pixelCount, info2.pixelCount, qualityOrdering)
                    .compare(info1.bitrate, info2.bitrate, qualityOrdering)
                    .result()
            }
        }

        private val isWithinMaxConstraints: Boolean
        private val isWithinMinConstraints: Boolean
        private val isWithinRendererCapabilities: Boolean
        private val bitrate: Int = format.bitrate
        private val pixelCount: Int = format.pixelCount
        private val preferredMimeTypeMatchIndex: Int
        private val preferredRoleFlagsScore: Int = getRoleFlagMatchScore(format.roleFlags, parameters.preferredVideoRoleFlags)
        private val hasMainOrNoRoleFlag: Boolean = format.roleFlags == 0 || (format.roleFlags and C.ROLE_FLAG_MAIN) != 0
        private val allowMixedMimeTypes: Boolean
        private val selectionEligibility: Int
        private val usesPrimaryDecoder: Boolean
        private val usesHardwareAcceleration: Boolean
        private val codecPreferenceScore: Int

        init {
            val requiredAdaptiveSupport =
                if (parameters.allowVideoNonSeamlessAdaptiveness) {
                    RendererCapabilities.ADAPTIVE_NOT_SEAMLESS or RendererCapabilities.ADAPTIVE_SEAMLESS
                } else {
                    RendererCapabilities.ADAPTIVE_SEAMLESS
                }
            allowMixedMimeTypes =
                parameters.allowVideoMixedMimeTypeAdaptiveness &&
                    (mixedMimeTypeAdaptationSupport and requiredAdaptiveSupport) != 0
            isWithinMaxConstraints =
                isSuitableForViewport &&
                    (format.width == Format.NO_VALUE || format.width <= parameters.maxVideoWidth) &&
                    (format.height == Format.NO_VALUE || format.height <= parameters.maxVideoHeight) &&
                    (format.frameRate == Format.NO_VALUE.toFloat() || format.frameRate <= parameters.maxVideoFrameRate) &&
                    (format.bitrate == Format.NO_VALUE || format.bitrate <= parameters.maxVideoBitrate)
            isWithinMinConstraints =
                isSuitableForViewport &&
                    (format.width == Format.NO_VALUE || format.width >= parameters.minVideoWidth) &&
                    (format.height == Format.NO_VALUE || format.height >= parameters.minVideoHeight) &&
                    (format.frameRate == Format.NO_VALUE.toFloat() || format.frameRate >= parameters.minVideoFrameRate) &&
                    (format.bitrate == Format.NO_VALUE || format.bitrate >= parameters.minVideoBitrate)
            isWithinRendererCapabilities = isSupported(formatSupport, /* allowExceedsCapabilities= */ false)

            var bestMimeTypeMatchIndex = Int.MAX_VALUE
            for (i in 0 until parameters.preferredVideoMimeTypes.size) {
                if (format.sampleMimeType != null &&
                    format.sampleMimeType == parameters.preferredVideoMimeTypes[i]
                ) {
                    bestMimeTypeMatchIndex = i
                    break
                }
            }
            preferredMimeTypeMatchIndex = bestMimeTypeMatchIndex
            usesPrimaryDecoder =
                RendererCapabilities.getDecoderSupport(formatSupport) == RendererCapabilities.DECODER_SUPPORT_PRIMARY
            usesHardwareAcceleration =
                RendererCapabilities.getHardwareAccelerationSupport(formatSupport) == RendererCapabilities.HARDWARE_ACCELERATION_SUPPORTED
            codecPreferenceScore = getVideoCodecPreferenceScore(format.sampleMimeType)
            selectionEligibility = evaluateSelectionEligibility(formatSupport, requiredAdaptiveSupport)
        }

        override fun getSelectionEligibility(): Int {
            return selectionEligibility
        }

        override fun isCompatibleForAdaptationWith(otherTrack: VideoTrackInfo): Boolean {
            return (allowMixedMimeTypes || Util.areEqual(format.sampleMimeType, otherTrack.format.sampleMimeType)) &&
                (parameters.allowVideoMixedDecoderSupportAdaptiveness ||
                    (this.usesPrimaryDecoder == otherTrack.usesPrimaryDecoder &&
                        this.usesHardwareAcceleration == otherTrack.usesHardwareAcceleration))
        }

        private fun evaluateSelectionEligibility(
            rendererSupport: Int,
            requiredAdaptiveSupport: Int
        ): Int {
            if ((format.roleFlags and C.ROLE_FLAG_TRICK_PLAY) != 0) {
                return SELECTION_ELIGIBILITY_NO
            }
            if (!isSupported(rendererSupport, parameters.exceedRendererCapabilitiesIfNecessary)) {
                return SELECTION_ELIGIBILITY_NO
            }
            if (!isWithinMaxConstraints && !parameters.exceedVideoConstraintsIfNecessary) {
                return SELECTION_ELIGIBILITY_NO
            }
            return if (isSupported(rendererSupport, /* allowExceedsCapabilities= */ false) &&
                isWithinMinConstraints &&
                isWithinMaxConstraints &&
                format.bitrate != Format.NO_VALUE &&
                !parameters.forceHighestSupportedBitrate &&
                !parameters.forceLowestBitrate &&
                (rendererSupport and requiredAdaptiveSupport) != 0
            ) {
                SELECTION_ELIGIBILITY_ADAPTIVE
            } else {
                SELECTION_ELIGIBILITY_FIXED
            }
        }
    }

    private class AudioTrackInfo(
        rendererIndex: Int,
        trackGroup: TrackGroup,
        trackIndex: Int,
        private val parameters: Parameters,
        formatSupport: Int,
        hasMappedVideoTracks: Boolean,
        withinAudioChannelCountConstraints: Predicate<Format>
    ) : TrackInfo<AudioTrackInfo>(rendererIndex, trackGroup, trackIndex), Comparable<AudioTrackInfo> {

        companion object {
            fun createForTrackGroup(
                rendererIndex: Int,
                trackGroup: TrackGroup,
                params: Parameters,
                formatSupport: IntArray,
                hasMappedVideoTracks: Boolean,
                withinAudioChannelCountConstraints: Predicate<Format>
            ): ImmutableList<AudioTrackInfo> {
                val listBuilder = ImmutableList.builder<AudioTrackInfo>()
                for (i in 0 until trackGroup.length) {
                    listBuilder.add(
                        AudioTrackInfo(
                            rendererIndex,
                            trackGroup,
                            /* trackIndex= */ i,
                            params,
                            formatSupport[i],
                            hasMappedVideoTracks,
                            withinAudioChannelCountConstraints
                        )
                    )
                }
                return listBuilder.build()
            }

            fun compareSelections(infos1: List<AudioTrackInfo>, infos2: List<AudioTrackInfo>): Int {
                return max(infos1).compareTo(max(infos2))
            }
        }

        private val selectionEligibility: Int
        private val isWithinConstraints: Boolean
        private val language: String? = normalizeUndeterminedLanguageToNull(format.language)
        private val isWithinRendererCapabilities: Boolean = isSupported(formatSupport, /* allowExceedsCapabilities= */ false)
        private val preferredLanguageScore: Int
        private val preferredLanguageIndex: Int
        private val preferredRoleFlagsScore: Int = getRoleFlagMatchScore(format.roleFlags, parameters.preferredAudioRoleFlags)
        private val hasMainOrNoRoleFlag: Boolean = format.roleFlags == 0 || (format.roleFlags and C.ROLE_FLAG_MAIN) != 0
        private val localeLanguageMatchIndex: Int
        private val localeLanguageScore: Int
        private val isDefaultSelectionFlag: Boolean = (format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0
        private val channelCount: Int = format.channelCount
        private val sampleRate: Int = format.sampleRate
        private val bitrate: Int = format.bitrate
        private val preferredMimeTypeMatchIndex: Int
        private val usesPrimaryDecoder: Boolean
        private val usesHardwareAcceleration: Boolean

        init {
            var bestLanguageScore = 0
            var bestLanguageIndex = Int.MAX_VALUE
            for (i in 0 until parameters.preferredAudioLanguages.size) {
                val score =
                    getFormatLanguageScore(
                        format,
                        parameters.preferredAudioLanguages[i],
                        /* allowUndeterminedFormatLanguage= */ false
                    )
                if (score > 0) {
                    bestLanguageIndex = i
                    bestLanguageScore = score
                    break
                }
            }
            preferredLanguageIndex = bestLanguageIndex
            preferredLanguageScore = bestLanguageScore

            isWithinConstraints =
                (format.bitrate == Format.NO_VALUE || format.bitrate <= parameters.maxAudioBitrate) &&
                    (format.channelCount == Format.NO_VALUE || format.channelCount <= parameters.maxAudioChannelCount) &&
                    withinAudioChannelCountConstraints.apply(format)

            val localeLanguages = Util.getSystemLanguageCodes()
            var bestLocaleMatchIndex = Int.MAX_VALUE
            var bestLocaleMatchScore = 0
            for (i in localeLanguages.indices) {
                val score =
                    getFormatLanguageScore(
                        format, localeLanguages[i], /* allowUndeterminedFormatLanguage= */ false
                    )
                if (score > 0) {
                    bestLocaleMatchIndex = i
                    bestLocaleMatchScore = score
                    break
                }
            }
            localeLanguageMatchIndex = bestLocaleMatchIndex
            localeLanguageScore = bestLocaleMatchScore

            var bestMimeTypeMatchIndex = Int.MAX_VALUE
            for (i in 0 until parameters.preferredAudioMimeTypes.size) {
                if (format.sampleMimeType != null &&
                    format.sampleMimeType == parameters.preferredAudioMimeTypes[i]
                ) {
                    bestMimeTypeMatchIndex = i
                    break
                }
            }
            preferredMimeTypeMatchIndex = bestMimeTypeMatchIndex
            usesPrimaryDecoder =
                RendererCapabilities.getDecoderSupport(formatSupport) == RendererCapabilities.DECODER_SUPPORT_PRIMARY
            usesHardwareAcceleration =
                RendererCapabilities.getHardwareAccelerationSupport(formatSupport) == RendererCapabilities.HARDWARE_ACCELERATION_SUPPORTED
            selectionEligibility = evaluateSelectionEligibility(formatSupport, hasMappedVideoTracks)
        }

        override fun getSelectionEligibility(): Int {
            return selectionEligibility
        }

        override fun isCompatibleForAdaptationWith(otherTrack: AudioTrackInfo): Boolean {
            return (parameters.allowAudioMixedChannelCountAdaptiveness ||
                (format.channelCount != Format.NO_VALUE && format.channelCount == otherTrack.format.channelCount)) &&
                (parameters.allowAudioMixedMimeTypeAdaptiveness ||
                    (format.sampleMimeType != null && TextUtils.equals(format.sampleMimeType, otherTrack.format.sampleMimeType))) &&
                (parameters.allowAudioMixedSampleRateAdaptiveness ||
                    (format.sampleRate != Format.NO_VALUE && format.sampleRate == otherTrack.format.sampleRate)) &&
                (parameters.allowAudioMixedDecoderSupportAdaptiveness ||
                    (this.usesPrimaryDecoder == otherTrack.usesPrimaryDecoder &&
                        this.usesHardwareAcceleration == otherTrack.usesHardwareAcceleration))
        }

        override fun compareTo(other: AudioTrackInfo): Int {
            val qualityOrdering =
                if (isWithinConstraints && isWithinRendererCapabilities) {
                    FORMAT_VALUE_ORDERING
                } else {
                    FORMAT_VALUE_ORDERING.reverse()
                }
            return ComparisonChain.start()
                .compareFalseFirst(this.isWithinRendererCapabilities, other.isWithinRendererCapabilities)
                .compare(this.preferredLanguageIndex, other.preferredLanguageIndex, Ordering.natural<Comparable<*>>().reverse())
                .compare(this.preferredLanguageScore, other.preferredLanguageScore)
                .compare(this.preferredRoleFlagsScore, other.preferredRoleFlagsScore)
                .compareFalseFirst(this.isDefaultSelectionFlag, other.isDefaultSelectionFlag)
                .compareFalseFirst(this.hasMainOrNoRoleFlag, other.hasMainOrNoRoleFlag)
                .compare(this.localeLanguageMatchIndex, other.localeLanguageMatchIndex, Ordering.natural<Comparable<*>>().reverse())
                .compare(this.localeLanguageScore, other.localeLanguageScore)
                .compareFalseFirst(this.isWithinConstraints, other.isWithinConstraints)
                .compare(this.preferredMimeTypeMatchIndex, other.preferredMimeTypeMatchIndex, Ordering.natural<Comparable<*>>().reverse())
                .compare(this.bitrate, other.bitrate, if (parameters.forceLowestBitrate) FORMAT_VALUE_ORDERING.reverse() else NO_ORDER)
                .compareFalseFirst(this.usesPrimaryDecoder, other.usesPrimaryDecoder)
                .compareFalseFirst(this.usesHardwareAcceleration, other.usesHardwareAcceleration)
                .compare(this.channelCount, other.channelCount, qualityOrdering)
                .compare(this.sampleRate, other.sampleRate, qualityOrdering)
                .compare(this.bitrate, other.bitrate, if (Util.areEqual(this.language, other.language)) qualityOrdering else NO_ORDER)
                .result()
        }

        private fun evaluateSelectionEligibility(
            rendererSupport: Int,
            hasMappedVideoTracks: Boolean
        ): Int {
            if (!isSupported(rendererSupport, parameters.exceedRendererCapabilitiesIfNecessary)) {
                return SELECTION_ELIGIBILITY_NO
            }
            if (!isWithinConstraints && !parameters.exceedAudioConstraintsIfNecessary) {
                return SELECTION_ELIGIBILITY_NO
            }
            return if (isSupported(rendererSupport, /* allowExceedsCapabilities= */ false) &&
                isWithinConstraints &&
                format.bitrate != Format.NO_VALUE &&
                !parameters.forceHighestSupportedBitrate &&
                !parameters.forceLowestBitrate &&
                (parameters.allowMultipleAdaptiveSelections || !hasMappedVideoTracks)
            ) {
                SELECTION_ELIGIBILITY_ADAPTIVE
            } else {
                SELECTION_ELIGIBILITY_FIXED
            }
        }
    }

    private class TextTrackInfo(
        rendererIndex: Int,
        trackGroup: TrackGroup,
        trackIndex: Int,
        parameters: Parameters,
        trackFormatSupport: Int,
        selectedAudioLanguage: String?
    ) : TrackInfo<TextTrackInfo>(rendererIndex, trackGroup, trackIndex), Comparable<TextTrackInfo> {

        companion object {
            fun createForTrackGroup(
                rendererIndex: Int,
                trackGroup: TrackGroup,
                params: Parameters,
                formatSupport: IntArray,
                selectedAudioLanguage: String?
            ): ImmutableList<TextTrackInfo> {
                val listBuilder = ImmutableList.builder<TextTrackInfo>()
                for (i in 0 until trackGroup.length) {
                    listBuilder.add(
                        TextTrackInfo(
                            rendererIndex, trackGroup, /* trackIndex= */ i, params, formatSupport[i], selectedAudioLanguage
                        )
                    )
                }
                return listBuilder.build()
            }

            fun compareSelections(infos1: List<TextTrackInfo>, infos2: List<TextTrackInfo>): Int {
                return infos1[0].compareTo(infos2[0])
            }
        }

        private val selectionEligibility: Int
        private val isWithinRendererCapabilities: Boolean = isSupported(trackFormatSupport, /* allowExceedsCapabilities= */ false)
        private val isDefault: Boolean
        private val isForced: Boolean
        private val preferredLanguageIndex: Int
        private val preferredLanguageScore: Int
        private val preferredRoleFlagsScore: Int = getRoleFlagMatchScore(format.roleFlags, parameters.preferredTextRoleFlags)
        private val selectedAudioLanguageScore: Int
        private val hasCaptionRoleFlags: Boolean = (format.roleFlags and (C.ROLE_FLAG_CAPTION or C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND)) != 0

        init {
            val maskedSelectionFlags = format.selectionFlags and parameters.ignoredTextSelectionFlags.inv()
            isDefault = (maskedSelectionFlags and C.SELECTION_FLAG_DEFAULT) != 0
            isForced = (maskedSelectionFlags and C.SELECTION_FLAG_FORCED) != 0
            var bestLanguageIndex = Int.MAX_VALUE
            var bestLanguageScore = 0
            val preferredLanguages =
                if (parameters.preferredTextLanguages.isEmpty()) {
                    ImmutableList.of("")
                } else {
                    parameters.preferredTextLanguages
                }
            for (i in 0 until preferredLanguages.size) {
                val score =
                    getFormatLanguageScore(
                        format, preferredLanguages[i], parameters.selectUndeterminedTextLanguage
                    )
                if (score > 0) {
                    bestLanguageIndex = i
                    bestLanguageScore = score
                    break
                }
            }
            preferredLanguageIndex = bestLanguageIndex
            preferredLanguageScore = bestLanguageScore
            val selectedAudioLanguageUndetermined = normalizeUndeterminedLanguageToNull(selectedAudioLanguage) == null
            selectedAudioLanguageScore = getFormatLanguageScore(format, selectedAudioLanguage, selectedAudioLanguageUndetermined)
            val isWithinConstraints =
                preferredLanguageScore > 0 ||
                    (parameters.preferredTextLanguages.isEmpty() && preferredRoleFlagsScore > 0) ||
                    isDefault ||
                    (isForced && selectedAudioLanguageScore > 0)
            selectionEligibility =
                if (isSupported(trackFormatSupport, parameters.exceedRendererCapabilitiesIfNecessary) && isWithinConstraints) {
                    SELECTION_ELIGIBILITY_FIXED
                } else {
                    SELECTION_ELIGIBILITY_NO
                }
        }

        override fun getSelectionEligibility(): Int {
            return selectionEligibility
        }

        override fun isCompatibleForAdaptationWith(otherTrack: TextTrackInfo): Boolean {
            return false
        }

        override fun compareTo(other: TextTrackInfo): Int {
            var chain =
                ComparisonChain.start()
                    .compareFalseFirst(this.isWithinRendererCapabilities, other.isWithinRendererCapabilities)
                    .compare(this.preferredLanguageIndex, other.preferredLanguageIndex, Ordering.natural<Comparable<*>>().reverse())
                    .compare(this.preferredLanguageScore, other.preferredRoleFlagsScore)
                    .compare(this.preferredRoleFlagsScore, other.preferredRoleFlagsScore)
                    .compareFalseFirst(this.isDefault, other.isDefault)
                    .compare(
                        this.isForced,
                        other.isForced,
                        if (preferredLanguageScore == 0) Ordering.natural() else Ordering.natural<Comparable<*>>().reverse()
                    )
                    .compare(this.selectedAudioLanguageScore, other.selectedAudioLanguageScore)
            if (preferredRoleFlagsScore == 0) {
                chain = chain.compareTrueFirst(this.hasCaptionRoleFlags, other.hasCaptionRoleFlags)
            }
            return chain.result()
        }
    }

    private class OtherTrackScore(format: Format, trackFormatSupport: Int) : Comparable<OtherTrackScore> {
        private val isDefault: Boolean = (format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0
        private val isWithinRendererCapabilities: Boolean = isSupported(trackFormatSupport, /* allowExceedsCapabilities= */ false)

        override fun compareTo(other: OtherTrackScore): Int {
            return ComparisonChain.start()
                .compareFalseFirst(this.isWithinRendererCapabilities, other.isWithinRendererCapabilities)
                .compareFalseFirst(this.isDefault, other.isDefault)
                .result()
        }
    }

    @RequiresApi(32)
    private class SpatializerWrapperV32(private val spatializer: Spatializer) {

        private val spatializationSupported: Boolean =
            spatializer.immersiveAudioLevel != Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE

        private var handler: Handler? = null
        private var listener: Spatializer.OnSpatializerStateChangedListener? = null

        companion object {
            fun tryCreateInstance(context: Context): SpatializerWrapperV32? {
                val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager?
                return if (audioManager == null) null else SpatializerWrapperV32(audioManager.spatializer)
            }
        }

        fun ensureInitialized(defaultTrackSelector: DefaultTrackSelector, looper: Looper) {
            if (listener != null || handler != null) {
                return
            }
            this.listener =
                object : Spatializer.OnSpatializerStateChangedListener {
                    override fun onSpatializerEnabledChanged(spatializer: Spatializer, enabled: Boolean) {
                        defaultTrackSelector.maybeInvalidateForAudioChannelCountConstraints()
                    }

                    override fun onSpatializerAvailableChanged(spatializer: Spatializer, available: Boolean) {
                        defaultTrackSelector.maybeInvalidateForAudioChannelCountConstraints()
                    }
                }
            this.handler = Handler(looper)
            spatializer.addOnSpatializerStateChangedListener({ runnable -> handler?.post(runnable) }, listener!!)
        }

        fun isSpatializationSupported(): Boolean {
            return spatializationSupported
        }

        fun isAvailable(): Boolean {
            return spatializer.isAvailable
        }

        fun isEnabled(): Boolean {
            return spatializer.isEnabled
        }

        fun canBeSpatialized(audioAttributes: AudioAttributes, format: Format): Boolean {
            val linearChannelCount =
                if (MimeTypes.AUDIO_E_AC3_JOC == format.sampleMimeType && format.channelCount == 16) {
                    12
                } else {
                    format.channelCount
                }
            val builder =
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(Util.getAudioTrackChannelConfig(linearChannelCount))
            if (format.sampleRate != Format.NO_VALUE) {
                builder.setSampleRate(format.sampleRate)
            }
            return spatializer.canBeSpatialized(
                audioAttributes.audioAttributesV21!!.audioAttributes, builder.build()
            )
        }

        fun release() {
            if (listener == null || handler == null) {
                return
            }
            spatializer.removeOnSpatializerStateChangedListener(listener!!)
            castNonNull(handler)?.removeCallbacksAndMessages(/* token= */ null)
            handler = null
            listener = null
        }
    }
}
