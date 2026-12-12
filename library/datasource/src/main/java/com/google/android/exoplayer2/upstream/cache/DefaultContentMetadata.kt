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

import com.google.common.base.Charsets
import java.nio.ByteBuffer
import java.util.Arrays
import java.util.Collections
import java.util.HashMap

/** Default implementation of [ContentMetadata]. Values are stored as byte arrays. */
class DefaultContentMetadata @JvmOverloads constructor(
    metadata: Map<String, ByteArray> = emptyMap()
) : ContentMetadata {

  private val metadata: Map<String, ByteArray> = Collections.unmodifiableMap(metadata)
  private var hashCode: Int = 0

  /**
   * Returns a copy [DefaultContentMetadata] with `mutations` applied. If `mutations` don't change anything, returns this instance.
   */
  fun copyWithMutationsApplied(mutations: ContentMetadataMutations): DefaultContentMetadata {
    val mutatedMetadata = applyMutations(metadata, mutations)
    if (isMetadataEqual(metadata, mutatedMetadata)) {
      return this
    }
    return DefaultContentMetadata(mutatedMetadata)
  }

  /** Returns the set of metadata entries in their raw byte array form. */
  fun entrySet(): Set<Map.Entry<String, ByteArray>> {
    return metadata.entries
  }

  override fun get(key: String?, defaultValue: ByteArray?): ByteArray? {
    val bytes = metadata[key]
    return if (bytes != null) Arrays.copyOf(bytes, bytes.size) else defaultValue
  }

  override fun get(key: String?, defaultValue: String?): String? {
    val bytes = metadata[key]
    return if (bytes != null) String(bytes, Charsets.UTF_8) else defaultValue
  }

  override fun get(key: String?, defaultValue: Long): Long {
    val bytes = metadata[key]
    return if (bytes != null) ByteBuffer.wrap(bytes).long else defaultValue
  }

  override fun contains(key: String?): Boolean {
    return metadata.containsKey(key)
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) {
      return true
    }
    if (other == null || javaClass != other.javaClass) {
      return false
    }
    return isMetadataEqual(metadata, (other as DefaultContentMetadata).metadata)
  }

  override fun hashCode(): Int {
    if (hashCode == 0) {
      var result = 0
      for ((key, value) in metadata.entries) {
        result += key.hashCode() xor Arrays.hashCode(value)
      }
      hashCode = result
    }
    return hashCode
  }

  companion object {
    /** An empty DefaultContentMetadata. */
    @JvmField
    val EMPTY = DefaultContentMetadata(emptyMap())

    private fun isMetadataEqual(first: Map<String, ByteArray>, second: Map<String, ByteArray>): Boolean {
      if (first.size != second.size) {
        return false
      }
      for ((key, value) in first.entries) {
        val otherValue = second[key]
        if (!Arrays.equals(value, otherValue)) {
          return false
        }
      }
      return true
    }

    private fun applyMutations(
        otherMetadata: Map<String, ByteArray>,
        mutations: ContentMetadataMutations
    ): Map<String, ByteArray> {
      val metadata = HashMap<String, ByteArray>(otherMetadata)
      removeValues(metadata, mutations.getRemovedValues())
      addValues(metadata, mutations.getEditedValues())
      return metadata
    }

    private fun removeValues(metadata: HashMap<String, ByteArray>, names: List<String>) {
      for (i in 0 until names.size) {
        metadata.remove(names[i])
      }
    }

    private fun addValues(metadata: HashMap<String, ByteArray>, values: Map<String, Any>) {
      for ((key, value) in values.entries) {
        metadata[key] = getBytes(value)
      }
    }

    private fun getBytes(value: Any): ByteArray {
      return when (value) {
        is Long -> ByteBuffer.allocate(8).putLong(value).array()
        is String -> value.toByteArray(Charsets.UTF_8)
        is ByteArray -> value
        else -> throw IllegalArgumentException()
      }
    }
  }
}
