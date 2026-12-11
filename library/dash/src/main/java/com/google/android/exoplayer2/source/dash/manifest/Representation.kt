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

import android.net.Uri
import androidx.annotation.VisibleForTesting
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.source.dash.DashSegmentIndex
import com.google.android.exoplayer2.source.dash.manifest.SegmentBase.MultiSegmentBase
import com.google.android.exoplayer2.source.dash.manifest.SegmentBase.SingleSegmentBase
import com.google.android.exoplayer2.util.Assertions.checkArgument
import com.google.common.collect.ImmutableList
import java.util.Collections

/** A DASH representation. */
abstract class Representation private constructor(
    /**
     * Identifies the revision of the media contained within the representation. If the media can
     * change over time (e.g. as a result of it being re-encoded), then this identifier can be set to
     * uniquely identify the revision of the media. The timestamp at which the media was encoded is
     * often a suitable.
     */
    @JvmField val revisionId: Long,
    /** The format of the representation. */
    @JvmField val format: Format,
    baseUrls: List<BaseUrl>,
    segmentBase: SegmentBase,
    inbandEventStreams: List<Descriptor>?,
    /** Essential properties in the representation. May be empty. */
    @JvmField val essentialProperties: List<Descriptor>,
    /** Supplemental properties in the adaptation set. May be empty. */
    @JvmField val supplementalProperties: List<Descriptor>
) {

  /** The base URLs of the representation. */
  @JvmField val baseUrls: ImmutableList<BaseUrl> = ImmutableList.copyOf(baseUrls)

  /** The in-band event streams in the representation. May be empty. */
  @JvmField val inbandEventStreams: List<Descriptor> =
      inbandEventStreams?.let { Collections.unmodifiableList(it) } ?: emptyList()

  /** The offset of the presentation timestamps in the media stream relative to media time. */
  @JvmField val presentationTimeOffsetUs: Long = segmentBase.presentationTimeOffsetUs

  /**
   * Returns a [RangedUri] defining the location of the representation's initialization data,
   * or null if no initialization data exists.
   */
  @JvmField val initializationUri: RangedUri? = segmentBase.getInitialization(this)

  init {
    checkArgument(baseUrls.isNotEmpty())
  }

  /**
   * Returns a [RangedUri] defining the location of the representation's segment index, or
   * null if the representation provides an index directly.
   */
  abstract val indexUri: RangedUri?

  /** Returns an index if the representation provides one directly, or null otherwise. */
  abstract val index: DashSegmentIndex?

  /** Returns a cache key for the representation if set, or null. */
  abstract val cacheKey: String?

  /** A DASH representation consisting of a single segment. */
  open class SingleSegmentRepresentation(
      revisionId: Long,
      format: Format,
      baseUrls: List<BaseUrl>,
      segmentBase: SingleSegmentBase,
      inbandEventStreams: List<Descriptor>?,
      essentialProperties: List<Descriptor>,
      supplementalProperties: List<Descriptor>,
      override val cacheKey: String?,
      /** The content length, or [C.LENGTH_UNSET] if unknown. */
      @JvmField val contentLength: Long
  ) : Representation(
      revisionId,
      format,
      baseUrls,
      segmentBase,
      inbandEventStreams,
      essentialProperties,
      supplementalProperties
  ) {

    /** The uri of the single segment. */
    @JvmField val uri: Uri = Uri.parse(baseUrls[0].url)

    override val indexUri: RangedUri? = segmentBase.getIndex()

    private val segmentIndex: SingleSegmentIndex? =
        if (indexUri != null) null else SingleSegmentIndex(RangedUri(null, 0, contentLength))

    override val index: DashSegmentIndex?
      get() = segmentIndex

    companion object {
      /**
       * Creates a new single segment representation.
       */
      @JvmStatic
      fun newInstance(
          revisionId: Long,
          format: Format,
          uri: String,
          initializationStart: Long,
          initializationEnd: Long,
          indexStart: Long,
          indexEnd: Long,
          inbandEventStreams: List<Descriptor>?,
          cacheKey: String?,
          contentLength: Long
      ): SingleSegmentRepresentation {
        val rangedUri =
            RangedUri(null, initializationStart, initializationEnd - initializationStart + 1)
        val segmentBase =
            SingleSegmentBase(rangedUri, 1, 0, indexStart, indexEnd - indexStart + 1)
        val baseUrls = ImmutableList.of(BaseUrl(uri))
        return SingleSegmentRepresentation(
            revisionId,
            format,
            baseUrls,
            segmentBase,
            inbandEventStreams,
            /* essentialProperties= */ ImmutableList.of(),
            /* supplementalProperties= */ ImmutableList.of(),
            cacheKey,
            contentLength)
      }
    }
  }

  /** A DASH representation consisting of multiple segments. */
  open class MultiSegmentRepresentation(
      revisionId: Long,
      format: Format,
      baseUrls: List<BaseUrl>,
      @JvmField @VisibleForTesting val segmentBase: MultiSegmentBase,
      inbandEventStreams: List<Descriptor>?,
      essentialProperties: List<Descriptor>,
      supplementalProperties: List<Descriptor>
  ) : Representation(
      revisionId,
      format,
      baseUrls,
      segmentBase,
      inbandEventStreams,
      essentialProperties,
      supplementalProperties
  ), DashSegmentIndex {

    override val indexUri: RangedUri?
      get() = null

    override val index: DashSegmentIndex
      get() = this

    override val cacheKey: String?
      get() = null

    // DashSegmentIndex implementation.

    override fun getSegmentUrl(segmentNum: Long): RangedUri {
      return segmentBase.getSegmentUrl(this, segmentNum)
    }

    override fun getSegmentNum(timeUs: Long, periodDurationUs: Long): Long {
      return segmentBase.getSegmentNum(timeUs, periodDurationUs)
    }

    override fun getTimeUs(segmentNum: Long): Long {
      return segmentBase.getSegmentTimeUs(segmentNum)
    }

    override fun getDurationUs(segmentNum: Long, periodDurationUs: Long): Long {
      return segmentBase.getSegmentDurationUs(segmentNum, periodDurationUs)
    }

    override fun getFirstSegmentNum(): Long {
      return segmentBase.getFirstSegmentNum()
    }

    override fun getFirstAvailableSegmentNum(periodDurationUs: Long, nowUnixTimeUs: Long): Long {
      return segmentBase.getFirstAvailableSegmentNum(periodDurationUs, nowUnixTimeUs)
    }

    override fun getSegmentCount(periodDurationUs: Long): Long {
      return segmentBase.getSegmentCount(periodDurationUs)
    }

    override fun getAvailableSegmentCount(periodDurationUs: Long, nowUnixTimeUs: Long): Long {
      return segmentBase.getAvailableSegmentCount(periodDurationUs, nowUnixTimeUs)
    }

    override fun getNextSegmentAvailableTimeUs(periodDurationUs: Long, nowUnixTimeUs: Long): Long {
      return segmentBase.getNextSegmentAvailableTimeUs(periodDurationUs, nowUnixTimeUs)
    }

    override fun isExplicit(): Boolean {
      return segmentBase.isExplicit()
    }
  }

  companion object {
    /** A default value for [revisionId]. */
    const val REVISION_ID_DEFAULT: Long = -1

    /**
     * Constructs a new instance.
     *
     * @param revisionId Identifies the revision of the content.
     * @param format The format of the representation.
     * @param baseUrls The list of base URLs of the representation.
     * @param segmentBase A segment base element for the representation.
     * @return The constructed instance.
     */
    @JvmStatic
    fun newInstance(
        revisionId: Long,
        format: Format,
        baseUrls: List<BaseUrl>,
        segmentBase: SegmentBase
    ): Representation {
      return newInstance(
          revisionId,
          format,
          baseUrls,
          segmentBase,
          /* inbandEventStreams= */ null,
          /* essentialProperties= */ ImmutableList.of(),
          /* supplementalProperties= */ ImmutableList.of(),
          /* cacheKey= */ null)
    }

    /**
     * Constructs a new instance.
     *
     * @param revisionId Identifies the revision of the content.
     * @param format The format of the representation.
     * @param baseUrls The list of base URLs of the representation.
     * @param segmentBase A segment base element for the representation.
     * @param inbandEventStreams The in-band event streams in the representation. May be null.
     * @param essentialProperties Essential properties in the representation. May be empty.
     * @param supplementalProperties Supplemental properties in the representation. May be empty.
     * @param cacheKey An optional key to be returned from [cacheKey], or null. This
     *     parameter is ignored if `segmentBase` consists of multiple segments.
     * @return The constructed instance.
     */
    @JvmStatic
    fun newInstance(
        revisionId: Long,
        format: Format,
        baseUrls: List<BaseUrl>,
        segmentBase: SegmentBase,
        inbandEventStreams: List<Descriptor>?,
        essentialProperties: List<Descriptor>,
        supplementalProperties: List<Descriptor>,
        cacheKey: String?
    ): Representation {
      return when (segmentBase) {
        is SingleSegmentBase -> {
          SingleSegmentRepresentation(
              revisionId,
              format,
              baseUrls,
              segmentBase,
              inbandEventStreams,
              essentialProperties,
              supplementalProperties,
              cacheKey,
              /* contentLength= */ C.LENGTH_UNSET.toLong())
        }
        is MultiSegmentBase -> {
          MultiSegmentRepresentation(
              revisionId,
              format,
              baseUrls,
              segmentBase,
              inbandEventStreams,
              essentialProperties,
              supplementalProperties)
        }
        else -> {
          throw IllegalArgumentException(
              "segmentBase must be of type SingleSegmentBase or MultiSegmentBase")
        }
      }
    }
  }
}
