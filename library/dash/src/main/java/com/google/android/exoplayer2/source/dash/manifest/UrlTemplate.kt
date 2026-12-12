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
package com.google.android.exoplayer2.source.dash.manifest

import java.util.Locale

/**
 * A template from which URLs can be built.
 *
 * <p>URLs are built according to the substitution rules defined in ISO/IEC 23009-1:2014 5.3.9.4.4.
 */
class UrlTemplate private constructor(
    private val urlPieces: Array<String>,
    private val identifiers: IntArray,
    private val identifierFormatTags: Array<String>,
    private val identifierCount: Int
) {

  /**
   * Constructs a Uri from the template, substituting in the provided arguments.
   *
   * <p>Arguments whose corresponding identifiers are not present in the template will be ignored.
   *
   * @param representationId The representation identifier.
   * @param segmentNumber The segment number.
   * @param bandwidth The bandwidth.
   * @param time The time as specified by the segment timeline.
   * @return The built Uri.
   */
  fun buildUri(representationId: String, segmentNumber: Long, bandwidth: Int, time: Long): String {
    val builder = StringBuilder()
    for (i in 0 until identifierCount) {
      builder.append(urlPieces[i])
      when (identifiers[i]) {
        REPRESENTATION_ID -> builder.append(representationId)
        NUMBER_ID -> builder.append(String.format(Locale.US, identifierFormatTags[i], segmentNumber))
        BANDWIDTH_ID -> builder.append(String.format(Locale.US, identifierFormatTags[i], bandwidth))
        TIME_ID -> builder.append(String.format(Locale.US, identifierFormatTags[i], time))
      }
    }
    builder.append(urlPieces[identifierCount])
    return builder.toString()
  }

  companion object {
    private const val REPRESENTATION = "RepresentationID"
    private const val NUMBER = "Number"
    private const val BANDWIDTH = "Bandwidth"
    private const val TIME = "Time"
    private const val ESCAPED_DOLLAR = "$$"
    private const val DEFAULT_FORMAT_TAG = "%01d"

    private const val REPRESENTATION_ID = 1
    private const val NUMBER_ID = 2
    private const val BANDWIDTH_ID = 3
    private const val TIME_ID = 4

    /**
     * Compile an instance from the provided template string.
     *
     * @param template The template.
     * @return The compiled instance.
     * @throws IllegalArgumentException If the template string is malformed.
     */
    @JvmStatic
    fun compile(template: String): UrlTemplate {
      val urlPieces = arrayOfNulls<String>(5)
      val identifiers = IntArray(4)
      val identifierFormatTags = arrayOfNulls<String>(4)
      val identifierCount = parseTemplate(template, urlPieces, identifiers, identifierFormatTags)
      @Suppress("UNCHECKED_CAST")
      return UrlTemplate(urlPieces as Array<String>, identifiers, identifierFormatTags as Array<String>, identifierCount)
    }

    private fun parseTemplate(
        template: String,
        urlPieces: Array<String?>,
        identifiers: IntArray,
        identifierFormatTags: Array<String?>
    ): Int {
      urlPieces[0] = ""
      var templateIndex = 0
      var identifierCount = 0
      while (templateIndex < template.length) {
        val dollarIndex = template.indexOf("$", templateIndex)
        if (dollarIndex == -1) {
          urlPieces[identifierCount] = urlPieces[identifierCount] + template.substring(templateIndex)
          templateIndex = template.length
        } else if (dollarIndex != templateIndex) {
          urlPieces[identifierCount] = urlPieces[identifierCount] + template.substring(templateIndex, dollarIndex)
          templateIndex = dollarIndex
        } else if (template.startsWith(ESCAPED_DOLLAR, templateIndex)) {
          urlPieces[identifierCount] = urlPieces[identifierCount] + "$"
          templateIndex += 2
        } else {
          val secondIndex = template.indexOf("$", templateIndex + 1)
          var identifier = template.substring(templateIndex + 1, secondIndex)
          if (identifier == REPRESENTATION) {
            identifiers[identifierCount] = REPRESENTATION_ID
          } else {
            val formatTagIndex = identifier.indexOf("%0")
            var formatTag = DEFAULT_FORMAT_TAG
            if (formatTagIndex != -1) {
              formatTag = identifier.substring(formatTagIndex)
              if (!formatTag.endsWith("d") && !formatTag.endsWith("x") && !formatTag.endsWith("X")) {
                formatTag += "d"
              }
              identifier = identifier.substring(0, formatTagIndex)
            }
            when (identifier) {
              NUMBER -> identifiers[identifierCount] = NUMBER_ID
              BANDWIDTH -> identifiers[identifierCount] = BANDWIDTH_ID
              TIME -> identifiers[identifierCount] = TIME_ID
              else -> throw IllegalArgumentException("Invalid template: $template")
            }
            identifierFormatTags[identifierCount] = formatTag
          }
          identifierCount++
          urlPieces[identifierCount] = ""
          templateIndex = secondIndex + 1
        }
      }
      return identifierCount
    }
  }
}
