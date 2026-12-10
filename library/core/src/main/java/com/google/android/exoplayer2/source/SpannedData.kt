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
package com.google.android.exoplayer2.source

import android.util.SparseArray
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.Consumer
import kotlin.math.min

/**
 * Stores value objects associated with spans of integer keys.
 *
 * <p>This implementation is optimised for consecutive [get] calls with keys that are
 * close to each other in value.
 *
 * <p>Spans are defined by their own `startKey` (inclusive) and the `startKey` of the
 * next span (exclusive). The last span is open-ended.
 *
 * @param <V> The type of values stored in this collection.
 */
internal class SpannedData<V>(
    private val removeCallback: Consumer<V> = Consumer { _: V -> },
) {

    private val spans: SparseArray<V> = SparseArray()
    private var memoizedReadIndex: Int = C.INDEX_UNSET

    /**
     * Returns the value associated with the span covering `key`.
     *
     * <p>The collection must not be [empty][isEmpty].
     *
     * @param key The key to lookup in the collection. Must be greater than or equal to the previous
     *     value passed to [discardTo] (or zero after [clear] has been called).
     * @return The value associated with the provided key.
     */
    fun get(key: Int): V {
        if (memoizedReadIndex == C.INDEX_UNSET) {
            memoizedReadIndex = 0
        }
        while ((memoizedReadIndex > 0) && key < spans.keyAt(memoizedReadIndex)) {
            memoizedReadIndex--
        }
        while (memoizedReadIndex < spans.size() - 1 && key >= spans.keyAt(memoizedReadIndex + 1)) {
            memoizedReadIndex++
        }
        return spans.valueAt(memoizedReadIndex)
    }

    /**
     * Adds a new span to the end starting at `startKey` and containing `value`.
     *
     * <p>`startKey` must be greater than or equal to the start key of the previous span. If
     * they're equal, the previous span is overwritten and it's passed to `removeCallback` (if
     * set).
     */
    fun appendSpan(startKey: Int, value: V) {
        if (memoizedReadIndex == C.INDEX_UNSET) {
            checkState(spans.size() == 0)
            memoizedReadIndex = 0
        }

        if (spans.size() > 0) {
            val lastStartKey = spans.keyAt(spans.size() - 1)
            checkArgument(startKey >= lastStartKey)
            if (lastStartKey == startKey) {
                removeCallback.accept(spans.valueAt(spans.size() - 1))
            }
        }
        spans.append(startKey, value)
    }

    /**
     * Returns the value associated with the end span. This is either the last value passed to [appendSpan],
     * or the value of the span covering the index passed to [discardFrom].
     *
     * <p>The collection must not be [empty][isEmpty].
     */
    fun getEndValue(): V {
        return spans.size().let { size -> spans.valueAt(size - 1) }
    }

    /**
     * Discard the spans from the start up to `discardToKey`.
     *
     * <p>The span associated with `discardToKey` is not discarded (which means the last span is
     * never discarded).
     */
    fun discardTo(discardToKey: Int) {
        var i = 0
        while (i < spans.size() - 1 && discardToKey >= spans.keyAt(i + 1)) {
            removeCallback.accept(spans.valueAt(i))
            spans.removeAt(i)
            if (memoizedReadIndex > 0) {
                memoizedReadIndex--
            }
            i++
        }
    }

    /**
     * Discard the spans from the end back to `discardFromKey`.
     *
     * <p>The span associated with `discardFromKey` is not discarded.
     */
    fun discardFrom(discardFromKey: Int) {
        var i = spans.size() - 1
        while (i >= 0 && discardFromKey < spans.keyAt(i)) {
            removeCallback.accept(spans.valueAt(i))
            spans.removeAt(i)
            i--
        }
        memoizedReadIndex = if (spans.size() > 0) min(memoizedReadIndex, spans.size() - 1) else C.INDEX_UNSET
    }

    /** Remove all spans. */
    fun clear() {
        for (i in 0 until spans.size()) {
            removeCallback.accept(spans.valueAt(i))
        }
        memoizedReadIndex = C.INDEX_UNSET
        spans.clear()
    }

    /** Returns true if the collection is empty. */
    fun isEmpty(): Boolean {
        return spans.size() == 0
    }
}
