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
package com.google.android.exoplayer2.upstream

import java.util.ArrayList

/**
 * Calculate any percentile over a sliding window of weighted values. A maximum weight is
 * configured. Once the total weight of the values reaches the maximum weight, the oldest value is
 * reduced in weight until it reaches zero and is removed. This maintains a constant total weight,
 * equal to the maximum allowed, at the steady state.
 *
 * This class can be used for bandwidth estimation based on a sliding window of past transfer
 * rate observations. This is an alternative to sliding mean and exponential averaging which suffer
 * from susceptibility to outliers and slow adaptation to step functions.
 *
 * @see <a href="http://en.wikipedia.org/wiki/Moving_average">Wiki: Moving average</a>
 * @see <a href="http://en.wikipedia.org/wiki/Selection_algorithm">Wiki: Selection algorithm</a>
 */
class SlidingPercentile(private val maxWeight: Int) {

    private val samples = ArrayList<Sample>()
    private val recycledSamples = arrayOfNulls<Sample>(MAX_RECYCLED_SAMPLES)

    private var currentSortOrder = SORT_ORDER_NONE
    private var nextSampleIndex = 0
    private var totalWeight = 0
    private var recycledSampleCount = 0

    /** Resets the sliding percentile. */
    fun reset() {
        samples.clear()
        currentSortOrder = SORT_ORDER_NONE
        nextSampleIndex = 0
        totalWeight = 0
    }

    /**
     * Adds a new weighted value.
     *
     * @param weight The weight of the new observation.
     * @param value The value of the new observation.
     */
    fun addSample(weight: Int, value: Float) {
        ensureSortedByIndex()

        val newSample = if (recycledSampleCount > 0) {
            recycledSamples[--recycledSampleCount]!!
        } else {
            Sample()
        }
        newSample.index = nextSampleIndex++
        newSample.weight = weight
        newSample.value = value
        samples.add(newSample)
        totalWeight += weight

        while (totalWeight > maxWeight) {
            val excessWeight = totalWeight - maxWeight
            val oldestSample = samples[0]
            if (oldestSample.weight <= excessWeight) {
                totalWeight -= oldestSample.weight
                samples.removeAt(0)
                if (recycledSampleCount < MAX_RECYCLED_SAMPLES) {
                    recycledSamples[recycledSampleCount++] = oldestSample
                }
            } else {
                oldestSample.weight -= excessWeight
                totalWeight -= excessWeight
            }
        }
    }

    /**
     * Computes a percentile by integration.
     *
     * @param percentile The desired percentile, expressed as a fraction in the range (0,1].
     * @return The requested percentile value or [Float.NaN] if no samples have been added.
     */
    fun getPercentile(percentile: Float): Float {
        ensureSortedByValue()
        val desiredWeight = percentile * totalWeight
        var accumulatedWeight = 0
        for (i in samples.indices) {
            val currentSample = samples[i]
            accumulatedWeight += currentSample.weight
            if (accumulatedWeight >= desiredWeight) {
                return currentSample.value
            }
        }
        // Clamp to maximum value or NaN if no values.
        return if (samples.isEmpty()) Float.NaN else samples[samples.size - 1].value
    }

    /** Sorts the samples by index. */
    private fun ensureSortedByIndex() {
        if (currentSortOrder != SORT_ORDER_BY_INDEX) {
            samples.sortWith(INDEX_COMPARATOR)
            currentSortOrder = SORT_ORDER_BY_INDEX
        }
    }

    /** Sorts the samples by value. */
    private fun ensureSortedByValue() {
        if (currentSortOrder != SORT_ORDER_BY_VALUE) {
            samples.sortWith(VALUE_COMPARATOR)
            currentSortOrder = SORT_ORDER_BY_VALUE
        }
    }

    private class Sample {
        @JvmField var index: Int = 0
        @JvmField var weight: Int = 0
        @JvmField var value: Float = 0f
    }

    companion object {
        // Orderings.
        private val INDEX_COMPARATOR = Comparator<Sample> { a, b -> a.index - b.index }
        private val VALUE_COMPARATOR = Comparator<Sample> { a, b -> a.value.compareTo(b.value) }

        private const val SORT_ORDER_NONE = -1
        private const val SORT_ORDER_BY_VALUE = 0
        private const val SORT_ORDER_BY_INDEX = 1

        private const val MAX_RECYCLED_SAMPLES = 5
    }
}
