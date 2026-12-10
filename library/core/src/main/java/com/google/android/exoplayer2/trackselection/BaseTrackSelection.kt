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

import android.os.SystemClock
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.source.TrackGroup
import com.google.android.exoplayer2.source.chunk.MediaChunk
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Util
import java.util.Arrays
import kotlin.math.max

/** An abstract base class suitable for most [ExoTrackSelection] implementations. */
abstract class BaseTrackSelection @JvmOverloads constructor(
    group: TrackGroup,
    tracks: IntArray,
    private val type: Int = TrackSelection.TYPE_UNSET
) : ExoTrackSelection {

    /** The selected [TrackGroup]. */
    @JvmField protected val group: TrackGroup

    /** The number of selected tracks within the [TrackGroup]. Always greater than zero. */
    @JvmField protected val length: Int

    /** The indices of the selected tracks in [group], in order of decreasing bandwidth. */
    @JvmField protected val tracks: IntArray

    /** The [Format]s of the selected tracks, in order of decreasing bandwidth. */
    private val formats: Array<Format>

    /** Selected track exclusion timestamps, in order of decreasing bandwidth. */
    private val excludeUntilTimes: LongArray

    // Lazily initialized hashcode.
    private var hashCode: Int = 0

    /**
     * @param group The [TrackGroup]. Must not be null.
     * @param tracks The indices of the selected tracks within the [TrackGroup]. Must not be
     *     null or empty. May be in any order.
     */
    constructor(group: TrackGroup, vararg tracks: Int) : this(group, tracks, TrackSelection.TYPE_UNSET)

    init {
        Assertions.checkState(tracks.isNotEmpty())
        this.group = Assertions.checkNotNull(group)!!
        this.length = tracks.size
        // Set the formats, sorted in order of decreasing bandwidth.
        val nonNullFormats = Array(length) { i -> this.group.getFormat(tracks[i]) }
        // Sort in order of decreasing bandwidth.
        Arrays.sort(nonNullFormats) { a, b -> b.bitrate - a.bitrate }
        this.formats = nonNullFormats
        // Set the format indices in the same order.
        this.tracks = IntArray(length)
        for (i in 0 until length) {
            this.tracks[i] = this.group.indexOf(this.formats[i])
        }
        excludeUntilTimes = LongArray(length)
    }

    // TrackSelection implementation.

    override fun getType(): Int {
        return type
    }

    override fun getTrackGroup(): TrackGroup {
        return group
    }

    override fun length(): Int {
        return tracks.size
    }

    override fun getFormat(index: Int): Format {
        return formats[index]
    }

    override fun getIndexInTrackGroup(index: Int): Int {
        return tracks[index]
    }

    override fun indexOf(format: Format?): Int {
        for (i in 0 until length) {
            if (formats[i] === format) {
                return i
            }
        }
        return C.INDEX_UNSET
    }

    override fun indexOf(indexInTrackGroup: Int): Int {
        for (i in 0 until length) {
            if (tracks[i] == indexInTrackGroup) {
                return i
            }
        }
        return C.INDEX_UNSET
    }

    // ExoTrackSelection specific methods.

    override fun getSelectedFormat(): Format {
        return formats[getSelectedIndex()]
    }

    override fun getSelectedIndexInTrackGroup(): Int {
        return tracks[getSelectedIndex()]
    }

    override fun enable() {
        // Do nothing.
    }

    override fun disable() {
        // Do nothing.
    }

    override fun onPlaybackSpeed(playbackSpeed: Float) {
        // Do nothing.
    }

    override fun evaluateQueueSize(playbackPositionUs: Long, queue: List<MediaChunk?>?): Int {
        return queue?.size ?: 0
    }

    override fun blacklist(index: Int, exclusionDurationMs: Long): Boolean {
        val nowMs = SystemClock.elapsedRealtime()
        var canExclude = isBlacklisted(index, nowMs)
        var i = 0
        while (i < length && !canExclude) {
            canExclude = i != index && !isBlacklisted(i, nowMs)
            i++
        }
        if (!canExclude) {
            return false
        }
        excludeUntilTimes[index] =
            max(
                excludeUntilTimes[index],
                Util.addWithOverflowDefault(nowMs, exclusionDurationMs, Long.MAX_VALUE)
            )
        return true
    }

    override fun isBlacklisted(index: Int, nowMs: Long): Boolean {
        return excludeUntilTimes[index] > nowMs
    }

    // Object overrides.

    override fun hashCode(): Int {
        if (hashCode == 0) {
            hashCode = 31 * System.identityHashCode(group) + tracks.contentHashCode()
        }
        return hashCode
    }

    // Track groups are compared by identity not value, as distinct groups may have the same value.
    override fun equals(other: Any?): Boolean {
        if (this === other) {
            return true
        }
        if (other == null || javaClass != other.javaClass) {
            return false
        }
        val otherSelection = other as BaseTrackSelection
        return group === otherSelection.group && tracks.contentEquals(otherSelection.tracks)
    }
}
