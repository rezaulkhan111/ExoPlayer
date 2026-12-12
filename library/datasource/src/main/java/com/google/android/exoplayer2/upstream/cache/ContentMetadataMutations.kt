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
package com.google.android.exoplayer2.upstream.cache

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.errorprone.annotations.CanIgnoreReturnValue
import java.util.ArrayList
import java.util.Arrays
import java.util.Collections
import java.util.HashMap

/**
 * Defines multiple mutations on metadata value which are applied atomically. This class isn't
 * thread safe.
 */
open class ContentMetadataMutations {

  private val editedValues: MutableMap<String, Any> = HashMap()
  private val removedValues: MutableList<String> = ArrayList()

  /**
   * Adds a mutation to set a metadata value.
   *
   * @param name The name of the metadata value.
   * @param value The value to be set.
   * @return This instance, for convenience.
   */
  @CanIgnoreReturnValue
  fun set(name: String, value: String): ContentMetadataMutations {
    return checkAndSet(name, value)
  }

  /**
   * Adds a mutation to set a metadata value.
   *
   * @param name The name of the metadata value.
   * @param value The value to be set.
   * @return This instance, for convenience.
   */
  @CanIgnoreReturnValue
  fun set(name: String, value: Long): ContentMetadataMutations {
    return checkAndSet(name, value)
  }

  /**
   * Adds a mutation to set a metadata value.
   *
   * @param name The name of the metadata value.
   * @param value The value to be set.
   * @return This instance, for convenience.
   */
  @CanIgnoreReturnValue
  fun set(name: String, value: ByteArray): ContentMetadataMutations {
    return checkAndSet(name, Arrays.copyOf(value, value.size))
  }

  /**
   * Adds a mutation to remove a metadata value.
   *
   * @param name The name of the metadata value.
   * @return This instance, for convenience.
   */
  @CanIgnoreReturnValue
  fun remove(name: String): ContentMetadataMutations {
    removedValues.add(name)
    editedValues.remove(name)
    return this
  }

  /** Returns a list of names of metadata values to be removed. */
  fun getRemovedValues(): List<String> {
    return Collections.unmodifiableList(ArrayList(removedValues))
  }

  /** Returns a map of metadata name, value pairs to be set. Values are copied. */
  fun getEditedValues(): Map<String, Any> {
    val hashMap = HashMap<String, Any>(editedValues)
    for ((key, value) in hashMap.entries) {
      if (value is ByteArray) {
        hashMap[key] = Arrays.copyOf(value, value.size)
      }
    }
    return Collections.unmodifiableMap(hashMap)
  }

  @CanIgnoreReturnValue
  private fun checkAndSet(name: String, value: Any): ContentMetadataMutations {
    editedValues[checkNotNull(name)!!] = checkNotNull(value)!!
    removedValues.remove(name)
    return this
  }

  companion object {
    /**
     * Adds a mutation to set the [ContentMetadata.KEY_CONTENT_LENGTH] value, or to remove any
     * existing value if [C.LENGTH_UNSET] is passed.
     *
     * @param mutations The mutations to modify.
     * @param length The length value, or [C.LENGTH_UNSET] to remove any existing entry.
     * @return The mutations instance, for convenience.
     */
    @JvmStatic
    @CanIgnoreReturnValue
    fun setContentLength(mutations: ContentMetadataMutations, length: Long): ContentMetadataMutations {
      return if (length == C.LENGTH_UNSET.toLong()) {
        mutations.remove(ContentMetadata.KEY_CONTENT_LENGTH)
      } else {
        mutations.set(ContentMetadata.KEY_CONTENT_LENGTH, length)
      }
    }

    /**
     * Adds a mutation to set the [ContentMetadata.KEY_REDIRECTED_URI] value, or to remove any
     * existing entry if `null` is passed.
     *
     * @param mutations The mutations to modify.
     * @param uri The [Uri] value, or `null` to remove any existing entry.
     * @return The mutations instance, for convenience.
     */
    @JvmStatic
    @CanIgnoreReturnValue
    fun setRedirectedUri(mutations: ContentMetadataMutations, uri: Uri?): ContentMetadataMutations {
      return if (uri == null) {
        mutations.remove(ContentMetadata.KEY_REDIRECTED_URI)
      } else {
        mutations.set(ContentMetadata.KEY_REDIRECTED_URI, uri.toString())
      }
    }
  }
}
