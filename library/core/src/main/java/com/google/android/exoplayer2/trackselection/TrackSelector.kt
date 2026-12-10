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

import androidx.annotation.CallSuper
import com.google.android.exoplayer2.ExoPlaybackException
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.Renderer
import com.google.android.exoplayer2.RendererCapabilities
import com.google.android.exoplayer2.RendererConfiguration
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.audio.AudioAttributes
import com.google.android.exoplayer2.source.MediaSource.MediaPeriodId
import com.google.android.exoplayer2.source.TrackGroupArray
import com.google.android.exoplayer2.upstream.BandwidthMeter
import com.google.android.exoplayer2.util.Assertions.checkStateNotNull

/**
 * The component of an [ExoPlayer] responsible for selecting tracks to be consumed by each of
 * the player's [Renderer]s. The [DefaultTrackSelector] implementation should be
 * suitable for most use cases.
 *
 * <h2>Interactions with the player</h2>
 *
 * The following interactions occur between the player and its track selector during playback.
 *
 * <ul>
 *   <li>When the player is created it will initialize the track selector by calling [ ][.init].
 *   <li>When the player needs to make a track selection it will call [ ][.selectTracks]. This
 *       typically occurs at the start of playback, when the player starts to buffer a new period of
 *       the media being played, and when the track selector invalidates its previous selections.
 *   <li>The player may perform a track selection well in advance of the selected tracks becoming
 *       active, where active is defined to mean that the renderers are actually consuming media
 *       corresponding to the selection that was made. For example when playing media containing
 *       multiple periods, the track selection for a period is made when the player starts to buffer
 *       that period. Hence if the player's buffering policy is to maintain a 30 second buffer, the
 *       selection will occur approximately 30 seconds in advance of it becoming active. In fact the
 *       selection may never become active, for example if the user seeks to some other period of
 *       the media during the 30 second gap. The player indicates to the track selector when a
 *       selection it has previously made becomes active by calling [ ][.onSelectionActivated].
 *   <li>If the track selector wishes to indicate to the player that selections it has previously
 *       made are invalid, it can do so by calling [ ][InvalidationListener.onTrackSelectionsInvalidated] on the [InvalidationListener]
 *       that was passed to [.init]. A track selector
 *       may wish to do this if its configuration has changed, for example if it now wishes to
 *       prefer audio tracks in a particular language. This will trigger the player to make new
 *       track selections. Note that the player will have to re-buffer in the case that the new
 *       track selection for the currently playing period differs from the one that was invalidated.
 *       Implementing subclasses can trigger invalidation by calling [.invalidate], which
 *       will call [InvalidationListener.onTrackSelectionsInvalidated].
 *   <li>When the player is [released][Player.release], it will release the track
 *       selector by calling [.release].
 * </ul>
 *
 * <h2>Renderer configuration</h2>
 *
 * The [TrackSelectorResult] returned by [.selectTracks] contains not only [TrackSelection]s for each
 * renderer, but also [RendererConfiguration]s defining configuration parameters that the
 * renderers should apply when consuming the corresponding media. Whilst it may seem counter-
 * intuitive for a track selector to also specify renderer configuration information, in practice
 * the two are tightly bound together. It may only be possible to play a certain combination tracks
 * if the renderers are configured in a particular way. Equally, it may only be possible to
 * configure renderers in a particular way if certain tracks are selected. Hence it makes sense to
 * determine the track selection and corresponding renderer configurations in a single step.
 *
 * <h2>Threading model</h2>
 *
 * All calls made by the player into the track selector are on the player's internal playback
 * thread. The track selector may call [InvalidationListener.onTrackSelectionsInvalidated]
 * from any thread.
 */
abstract class TrackSelector {

    /** Notified when selections previously made by a [TrackSelector] are no longer valid. */
    fun interface InvalidationListener {
        /**
         * Called by a [TrackSelector] to indicate that selections it has previously made are no
         * longer valid. May be called from any thread.
         */
        fun onTrackSelectionsInvalidated()
    }

    private var listener: InvalidationListener? = null
    private var bandwidthMeter: BandwidthMeter? = null

    /**
     * Called by the player to initialize the selector.
     *
     * @param listener An invalidation listener that the selector can call to indicate that selections
     *     it has previously made are no longer valid.
     * @param bandwidthMeter A bandwidth meter which can be used by track selections to select tracks.
     */
    @CallSuper
    open fun init(listener: InvalidationListener, bandwidthMeter: BandwidthMeter) {
        this.listener = listener
        this.bandwidthMeter = bandwidthMeter
    }

    /**
     * Called by the player to release the selector. The selector cannot be used until [ ] [.init] is called again.
     */
    @CallSuper
    open fun release() {
        listener = null
        bandwidthMeter = null
    }

    /**
     * Called by the player to perform a track selection.
     *
     * @param rendererCapabilities The [RendererCapabilities] of the renderers for which tracks
     *     are to be selected.
     * @param trackGroups The available track groups.
     * @param periodId The [MediaPeriodId] of the period for which tracks are to be selected.
     * @param timeline The [Timeline] holding the period for which tracks are to be selected.
     * @return A [TrackSelectorResult] describing the track selections.
     * @throws ExoPlaybackException If an error occurs selecting tracks.
     */
    @Throws(ExoPlaybackException::class)
    abstract fun selectTracks(
        rendererCapabilities: Array<RendererCapabilities>,
        trackGroups: TrackGroupArray,
        periodId: MediaPeriodId,
        timeline: Timeline,
    ): TrackSelectorResult

    /**
     * Called by the player when a [TrackSelectorResult] previously generated by [ ] [.selectTracks] is activated.
     *
     * @param info The value of [TrackSelectorResult.info] in the activated selection.
     */
    abstract fun onSelectionActivated(info: Any?)

    /** Returns the current parameters for track selection. */
    open fun getParameters(): TrackSelectionParameters {
        return TrackSelectionParameters.DEFAULT_WITHOUT_CONTEXT
    }

    /**
     * Called by the player to provide parameters for track selection.
     *
     * Only supported if [isSetParametersSupported] returns true.
     *
     * @param parameters The parameters for track selection.
     */
    open fun setParameters(parameters: TrackSelectionParameters) {
        // Default implementation doesn't support this method.
    }

    /**
     * Returns if this `TrackSelector` supports [setParameters].
     *
     * The same value is always returned for a given `TrackSelector` instance.
     */
    open fun isSetParametersSupported(): Boolean {
        return false
    }

    /** Called by the player to set the [AudioAttributes] that will be used for playback. */
    open fun setAudioAttributes(audioAttributes: AudioAttributes) {
        // Default implementation is no-op.
    }

    /**
     * Calls [InvalidationListener.onTrackSelectionsInvalidated] to invalidate all previously
     * generated track selections.
     */
    protected fun invalidate() {
        listener?.onTrackSelectionsInvalidated()
    }

    /**
     * Returns a bandwidth meter which can be used by track selections to select tracks. Must only be
     * called when the track selector is [initialized][.init].
     */
    protected fun getBandwidthMeter(): BandwidthMeter {
        return checkStateNotNull(bandwidthMeter)!!
    }
}
