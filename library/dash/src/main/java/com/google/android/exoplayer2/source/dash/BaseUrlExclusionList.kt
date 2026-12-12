/*
 * Copyright (C) 2021 The Android Open Source Project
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
package com.google.android.exoplayer2.source.dash

import android.os.SystemClock
import android.util.Pair
import androidx.annotation.VisibleForTesting
import com.google.android.exoplayer2.source.dash.manifest.BaseUrl
import com.google.common.collect.Iterables
import java.util.ArrayList
import java.util.Collections
import java.util.HashMap
import java.util.HashSet
import java.util.Random
import kotlin.math.max

/**
 * Holds the state of [exclude] base URLs to be used to [selectBaseUrl] a base URL based on these exclusions.
 */
class BaseUrlExclusionList @VisibleForTesting internal constructor(private val random: Random) {

  private val excludedServiceLocations: MutableMap<String, Long> = HashMap()
  private val excludedPriorities: MutableMap<Int, Long> = HashMap()
  private val selectionsTaken: MutableMap<List<Pair<String, Int>>, BaseUrl> = HashMap()

  /** Creates an instance. */
  constructor() : this(Random())

  /**
   * Excludes the given base URL.
   *
   * @param baseUrlToExclude The base URL to exclude.
   * @param exclusionDurationMs The duration of exclusion, in milliseconds.
   */
  fun exclude(baseUrlToExclude: BaseUrl, exclusionDurationMs: Long) {
    val excludeUntilMs = SystemClock.elapsedRealtime() + exclusionDurationMs
    addExclusion(baseUrlToExclude.serviceLocation, excludeUntilMs, excludedServiceLocations)
    if (baseUrlToExclude.priority != BaseUrl.PRIORITY_UNSET) {
      addExclusion(baseUrlToExclude.priority, excludeUntilMs, excludedPriorities)
    }
  }

  /**
   * Selects the base URL to use from the given list.
   *
   * <p>The list is reduced by service location and priority of base URLs that have been passed to
   * [exclude]. The base URL to use is then selected from the remaining base
   * URLs by priority and weight.
   *
   * @param baseUrls The list of [BaseUrl] base URLs to select from.
   * @return The selected base URL after exclusion or null if all elements have been excluded.
   */
  fun selectBaseUrl(baseUrls: List<BaseUrl>): BaseUrl? {
    val includedBaseUrls = applyExclusions(baseUrls)
    if (includedBaseUrls.size < 2) {
      return Iterables.getFirst(includedBaseUrls, /* defaultValue= */ null)
    }
    // Sort by priority and service location to make the sort order of the candidates deterministic.
    Collections.sort(includedBaseUrls, ::compareBaseUrl)
    // Get candidates of the lowest priority from the head of the sorted list.
    val candidateKeys = ArrayList<Pair<String, Int>>()
    val lowestPriority = includedBaseUrls[0].priority
    for (i in includedBaseUrls.indices) {
      val baseUrl = includedBaseUrls[i]
      if (lowestPriority != baseUrl.priority) {
        if (candidateKeys.size == 1) {
          // Only a single candidate of lowest priority; no choice.
          return includedBaseUrls[0]
        }
        break
      }
      candidateKeys.add(Pair(baseUrl.serviceLocation, baseUrl.weight))
    }
    // Check whether selection has already been taken.
    var baseUrl = selectionsTaken[candidateKeys]
    if (baseUrl == null) {
      // Weighted random selection from multiple candidates of the same priority.
      baseUrl = selectWeighted(includedBaseUrls.subList(0, candidateKeys.size))
      // Remember the selection taken for later.
      selectionsTaken[candidateKeys] = baseUrl
    }
    return baseUrl
  }

  /**
   * Returns the number of priority levels for the given list of base URLs after exclusion.
   *
   * @param baseUrls The list of base URLs.
   * @return The number of priority levels after exclusion.
   */
  fun getPriorityCountAfterExclusion(baseUrls: List<BaseUrl>): Int {
    val priorities = HashSet<Int>()
    val includedBaseUrls = applyExclusions(baseUrls)
    for (i in includedBaseUrls.indices) {
      priorities.add(includedBaseUrls[i].priority)
    }
    return priorities.size
  }

  /** Resets the state. */
  fun reset() {
    excludedServiceLocations.clear()
    excludedPriorities.clear()
    selectionsTaken.clear()
  }

  // Internal methods.

  private fun applyExclusions(baseUrls: List<BaseUrl>): List<BaseUrl> {
    val nowMs = SystemClock.elapsedRealtime()
    removeExpiredExclusions(nowMs, excludedServiceLocations)
    removeExpiredExclusions(nowMs, excludedPriorities)
    val includedBaseUrls = ArrayList<BaseUrl>()
    for (i in baseUrls.indices) {
      val baseUrl = baseUrls[i]
      if (!excludedServiceLocations.containsKey(baseUrl.serviceLocation) &&
          !excludedPriorities.containsKey(baseUrl.priority)) {
        includedBaseUrls.add(baseUrl)
      }
    }
    return includedBaseUrls
  }

  private fun selectWeighted(candidates: List<BaseUrl>): BaseUrl {
    var totalWeight = 0
    for (i in candidates.indices) {
      totalWeight += candidates[i].weight
    }
    val randomChoice = random.nextInt(/* bound= */ totalWeight)
    totalWeight = 0
    for (i in candidates.indices) {
      val baseUrl = candidates[i]
      totalWeight += baseUrl.weight
      if (randomChoice < totalWeight) {
        return baseUrl
      }
    }
    return Iterables.getLast(candidates)
  }

  companion object {
    /**
     * Returns the number of priority levels of the given list of base URLs.
     *
     * @param baseUrls The list of base URLs.
     * @return The number of priority levels before exclusion.
     */
    @JvmStatic
    fun getPriorityCount(baseUrls: List<BaseUrl>): Int {
      val priorities = HashSet<Int>()
      for (i in baseUrls.indices) {
        priorities.add(baseUrls[i].priority)
      }
      return priorities.size
    }

    private fun <T> addExclusion(
        toExclude: T,
        excludeUntilMs: Long,
        currentExclusions: MutableMap<T, Long>
    ) {
      var untilMs = excludeUntilMs
      if (currentExclusions.containsKey(toExclude)) {
        untilMs = max(untilMs, currentExclusions[toExclude]!!)
      }
      currentExclusions[toExclude] = untilMs
    }

    private fun <T> removeExpiredExclusions(nowMs: Long, exclusions: MutableMap<T, Long>) {
      val expiredExclusions = ArrayList<T>()
      for ((key, value) in exclusions) {
        if (value <= nowMs) {
          expiredExclusions.add(key)
        }
      }
      for (i in expiredExclusions.indices) {
        exclusions.remove(expiredExclusions[i])
      }
    }

    /** Compare by priority and service location. */
    private fun compareBaseUrl(a: BaseUrl, b: BaseUrl): Int {
      val compare = a.priority.compareTo(b.priority)
      return if (compare != 0) compare else a.serviceLocation.compareTo(b.serviceLocation)
    }
  }
}
