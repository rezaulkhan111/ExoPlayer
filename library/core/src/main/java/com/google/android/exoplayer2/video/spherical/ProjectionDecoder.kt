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
package com.google.android.exoplayer2.video.spherical

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.util.ParsableBitArray
import com.google.android.exoplayer2.util.ParsableByteArray
import com.google.android.exoplayer2.util.Util
import com.google.android.exoplayer2.video.spherical.Projection.Mesh
import com.google.android.exoplayer2.video.spherical.Projection.SubMesh
import java.util.ArrayList
import java.util.zip.Inflater

/**
 * A decoder for the projection mesh.
 *
 * <p>The mesh boxes parsed are described at <a
 * href="https://github.com/google/spatial-media/blob/master/docs/spherical-video-v2-rfc.md">
 * Spherical Video V2 RFC</a>.
 *
 * <p>The decoder does not perform CRC checks at the moment.
 */
internal object ProjectionDecoder {

  private const val TYPE_YTMP = 0x79746d70
  private const val TYPE_MSHP = 0x6d736870
  private const val TYPE_RAW = 0x72617720
  private const val TYPE_DFL8 = 0x64666c38
  private const val TYPE_MESH = 0x6d657368
  private const val TYPE_PROJ = 0x70726f6a

  // Limits to prevent a bad file from creating an OOM situation. We don't expect a mesh to
  // exceed these limits.
  private const val MAX_COORDINATE_COUNT = 10_000
  private const val MAX_VERTEX_COUNT = 32 * 1000
  private const val MAX_TRIANGLE_INDICES = 128 * 1000

  /**
   * Decodes the projection data.
   *
   * @param projectionData The projection data.
   * @param stereoMode A [C.StereoMode] value.
   * @return The projection or null if the data can't be decoded.
   */
  @JvmStatic
  fun decode(projectionData: ByteArray, stereoMode: Int): Projection? {
    val input = ParsableByteArray(projectionData)
    // MP4 containers include the proj box but webm containers do not.
    // Both containers use mshp.
    var meshes: ArrayList<Mesh>? = null
    try {
      meshes = if (isProj(input)) parseProj(input) else parseMshp(input)
    } catch (ignored: ArrayIndexOutOfBoundsException) {
      // Do nothing.
    }
    if (meshes == null) {
      return null
    } else {
      return when (meshes.size) {
        1 -> Projection(meshes[0], stereoMode)
        2 -> Projection(meshes[0], meshes[1], stereoMode)
        else -> null
      }
    }
  }

  /** Returns true if the input contains a proj box. Indicates MP4 container. */
  private fun isProj(input: ParsableByteArray): Boolean {
    input.skipBytes(4) // size
    val type = input.readInt()
    input.setPosition(0)
    return type == TYPE_PROJ
  }

  private fun parseProj(input: ParsableByteArray): ArrayList<Mesh>? {
    input.skipBytes(8) // size and type.
    var position = input.getPosition()
    val limit = input.limit()
    while (position < limit) {
      val childEnd = position + input.readInt()
      if (childEnd <= position || childEnd > limit) {
        return null
      }
      val childAtomType = input.readInt()
      // Some early files named the atom ytmp rather than mshp.
      if (childAtomType == TYPE_YTMP || childAtomType == TYPE_MSHP) {
        input.setLimit(childEnd)
        return parseMshp(input)
      }
      position = childEnd
      input.setPosition(position)
    }
    return null
  }

  private fun parseMshp(input: ParsableByteArray): ArrayList<Mesh>? {
    val version = input.readUnsignedByte()
    if (version != 0) {
      return null
    }
    input.skipBytes(7) // flags + crc.
    val encoding = input.readInt()
    var rawInput = input
    if (encoding == TYPE_DFL8) {
      val output = ParsableByteArray()
      val inflater = Inflater(true)
      try {
        if (!Util.inflate(input, output, inflater)) {
          return null
        }
      } finally {
        inflater.end()
      }
      rawInput = output
    } else if (encoding != TYPE_RAW) {
      return null
    }
    return parseRawMshpData(rawInput)
  }

  /** Parses MSHP data after the encoding_four_cc field. */
  private fun parseRawMshpData(input: ParsableByteArray): ArrayList<Mesh>? {
    val meshes = ArrayList<Mesh>()
    var position = input.getPosition()
    val limit = input.limit()
    while (position < limit) {
      val childEnd = position + input.readInt()
      if (childEnd <= position || childEnd > limit) {
        return null
      }
      val childAtomType = input.readInt()
      if (childAtomType == TYPE_MESH) {
        val mesh = parseMesh(input) ?: return null
        meshes.add(mesh)
      }
      position = childEnd
      input.setPosition(position)
    }
    return meshes
  }

  private fun parseMesh(input: ParsableByteArray): Mesh? {
    // Read the coordinates.
    val coordinateCount = input.readInt()
    if (coordinateCount > MAX_COORDINATE_COUNT) {
      return null
    }
    val coordinates = FloatArray(coordinateCount)
    for (coordinate in 0 until coordinateCount) {
      coordinates[coordinate] = input.readFloat()
    }
    // Read the vertices.
    val vertexCount = input.readInt()
    if (vertexCount > MAX_VERTEX_COUNT) {
      return null
    }

    val log2 = Math.log(2.0)
    val coordinateCountSizeBits = Math.ceil(Math.log(2.0 * coordinateCount) / log2).toInt()

    val bitInput = ParsableBitArray(input.data!!)
    bitInput.position = input.getPosition() * 8
    val vertices = FloatArray(vertexCount * 5)
    val coordinateIndices = IntArray(5)
    var vertexIndex = 0
    for (vertex in 0 until vertexCount) {
      for (i in 0 until 5) {
        val coordinateIndex =
          coordinateIndices[i] + decodeZigZag(bitInput.readBits(coordinateCountSizeBits))
        if (coordinateIndex >= coordinateCount || coordinateIndex < 0) {
          return null
        }
        vertices[vertexIndex++] = coordinates[coordinateIndex]
        coordinateIndices[i] = coordinateIndex
      }
    }

    // Pad to next byte boundary
    bitInput.position = (bitInput.position + 7) and -8

    val subMeshCount = bitInput.readBits(32)
    val subMeshes = arrayOfNulls<SubMesh>(subMeshCount)
    for (i in 0 until subMeshCount) {
      val textureId = bitInput.readBits(8)
      val drawMode = bitInput.readBits(8)
      val triangleIndexCount = bitInput.readBits(32)
      if (triangleIndexCount > MAX_TRIANGLE_INDICES) {
        return null
      }
      val vertexCountSizeBits = Math.ceil(Math.log(2.0 * vertexCount) / log2).toInt()
      var index = 0
      val triangleVertices = FloatArray(triangleIndexCount * 3)
      val textureCoords = FloatArray(triangleIndexCount * 2)
      for (counter in 0 until triangleIndexCount) {
        index += decodeZigZag(bitInput.readBits(vertexCountSizeBits))
        if (index < 0 || index >= vertexCount) {
          return null
        }
        triangleVertices[counter * 3] = vertices[index * 5]
        triangleVertices[counter * 3 + 1] = vertices[index * 5 + 1]
        triangleVertices[counter * 3 + 2] = vertices[index * 5 + 2]
        textureCoords[counter * 2] = vertices[index * 5 + 3]
        textureCoords[counter * 2 + 1] = vertices[index * 5 + 4]
      }
      subMeshes[i] = SubMesh(textureId, triangleVertices, textureCoords, drawMode)
    }
    return Mesh(*subMeshes.requireNoNulls())
  }

  /**
   * Decodes Zigzag encoding as described in
   * https://developers.google.com/protocol-buffers/docs/encoding#signed-integers
   */
  private fun decodeZigZag(n: Int): Int {
    return (n ushr 1) xor -(n and 1)
  }
}
