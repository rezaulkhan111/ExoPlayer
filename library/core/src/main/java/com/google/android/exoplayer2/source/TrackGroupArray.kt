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
package com.google.android.exoplayer2.source

import android.os.Bundle
import androidx.annotation.IntDef
import com.google.android.exoplayer2.Bundleable
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.BundleableUtil
import com.google.android.exoplayer2.util.Log
import com.google.common.collect.ImmutableList

/**
 * An immutable array of [TrackGroup]s.
 *
 * This class is typically used to represent all of the tracks available in a piece of media.
 * Tracks that are known to present the same content are grouped together (e.g., the same video feed
 * provided at different resolutions in an adaptive stream). Tracks that are known to present
 * different content are in separate track groups (e.g., an audio track will not be in the same
 * group as a video track, and an audio track in one language will be in a different group to an
 * audio track in another language).
 */
class TrackGroupArray(vararg trackGroups: TrackGroup) : Bundleable {

    private val trackGroups: ImmutableList<TrackGroup> = ImmutableList.copyOf(trackGroups)

    /** The number of groups in the array. Greater than or equal to zero. */
    @JvmField val length: Int = this.trackGroups.size

    // Lazily initialized hashcode.
    private var hashCode = 0

    init {
        verifyCorrectness()
    }

    /**
     * Returns the group at a given index.
     *
     * @param index The index of the group.
     * @return The group.
     */
    operator fun get(index: Int): TrackGroup {
        return trackGroups[index]
    }

    /**
     * Returns the index of a group within the array.
     *
     * @param group The group.
     * @return The index of the group, or [C.INDEX_UNSET] if no such group exists.
     */
    fun indexOf(group: TrackGroup?): Int {
        val index = trackGroups.indexOf(group)
        return if (index >= 0) index else C.INDEX_UNSET
    }

    /** Returns whether this track group array is empty. */
    fun isEmpty(): Boolean {
        return length == 0
    }

    override fun hashCode(): Int {
        if (hashCode == 0) {
            hashCode = trackGroups.hashCode()
        }
        return hashCode
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) {
            return true
        }
        if ((other == null) || (javaClass != other.javaClass)) {
            return false
        }
        val obj = other as TrackGroupArray
        return (length == obj.length) && (trackGroups == obj.trackGroups)
    }

    // Bundleable implementation.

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
    @IntDef(FIELD_TRACK_GROUPS)
    private annotation class FieldNumber

    override fun toBundle(): Bundle {
        val bundle = Bundle()
        bundle.putParcelableArrayList(
            keyForField(FIELD_TRACK_GROUPS), BundleableUtil.toBundleArrayList(trackGroups),
        )
        return bundle
    }

    private fun verifyCorrectness() {
        for (i in 0 until trackGroups.size) {
            for (j in (i + 1) until trackGroups.size) {
                if (trackGroups[i] == trackGroups[j]) {
                    Log.e(
                        TAG,
                        "",
                        IllegalArgumentException("Multiple identical TrackGroups added to one TrackGroupArray."),
                    )
                }
            }
        }
    }

    companion object {
        private const val TAG = "TrackGroupArray"

        /** The empty array. */
        @JvmField val EMPTY: TrackGroupArray = TrackGroupArray()

        private const val FIELD_TRACK_GROUPS = 0

        /** Object that can restores a TrackGroupArray from a [Bundle]. */
        @JvmField
        val CREATOR: Bundleable.Creator<TrackGroupArray> =
            object : Bundleable.Creator<TrackGroupArray> {
                override fun fromBundle(bundle: Bundle?): TrackGroupArray {
                    if (bundle == null) {
                        return TrackGroupArray()
                    }
                    @Suppress("DEPRECATION")
                    val trackGroupBundles: ArrayList<Bundle>? =
                        bundle.getParcelableArrayList(keyForField(FIELD_TRACK_GROUPS))
                    return if (trackGroupBundles == null) {
                        TrackGroupArray()
                    } else {
                        val list = BundleableUtil.fromBundleList(TrackGroup.CREATOR, trackGroupBundles)
                        @Suppress("UNCHECKED_CAST")
                        TrackGroupArray(*(list.toTypedArray() as Array<TrackGroup>))
                    }
                }
            }

        private fun keyForField(@FieldNumber field: Int): String {
            return field.toString(Character.MAX_RADIX)
        }
    }
}
