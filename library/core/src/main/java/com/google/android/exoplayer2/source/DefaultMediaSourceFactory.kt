/*
 * Copyright 2020 The Android Open Source Project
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

import android.content.Context
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.drm.DrmSessionManagerProvider
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory
import com.google.android.exoplayer2.extractor.Extractor
import com.google.android.exoplayer2.extractor.ExtractorInput
import com.google.android.exoplayer2.extractor.ExtractorOutput
import com.google.android.exoplayer2.extractor.ExtractorsFactory
import com.google.android.exoplayer2.extractor.PositionHolder
import com.google.android.exoplayer2.extractor.SeekMap
import com.google.android.exoplayer2.source.ads.AdsLoader
import com.google.android.exoplayer2.source.ads.AdsMediaSource
import com.google.android.exoplayer2.text.SubtitleDecoderFactory
import com.google.android.exoplayer2.text.SubtitleExtractor
import com.google.android.exoplayer2.ui.AdViewProvider
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.DefaultDataSource
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Assertions.checkStateNotNull
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.Util
import com.google.common.base.Supplier
import com.google.common.collect.ImmutableList
import com.google.common.primitives.Ints
import com.google.errorprone.annotations.CanIgnoreReturnValue
import java.io.IOException
import java.util.HashMap
import java.util.HashSet

/**
 * The default [MediaSource.Factory] implementation.
 *
 * <p>This implementation delegates calls to [createMediaSource] to the following
 * factories:
 *
 * <ul>
 *   <li>`DashMediaSource.Factory` if the item's [MediaItem.LocalConfiguration.uri]
 *       ends in '.mpd' or if its [MediaItem.LocalConfiguration.mimeType] is
 *       explicitly set to [MimeTypes.APPLICATION_MPD].
 *   <li>`HlsMediaSource.Factory` if the item's [MediaItem.LocalConfiguration.uri]
 *       ends in '.m3u8' or if its [MediaItem.LocalConfiguration.mimeType] is
 *       explicitly set to [MimeTypes.APPLICATION_M3U8].
 *   <li>`SsMediaSource.Factory` if the item's [MediaItem.LocalConfiguration.uri]
 *       ends in '.ism', '.ism/Manifest' or if its [MediaItem.LocalConfiguration.mimeType]
 *       is explicitly set to [MimeTypes.APPLICATION_SS].
 *   <li>[ProgressiveMediaSource.Factory] serves as a fallback if the item's [MediaItem.LocalConfiguration.uri]
 *       doesn't match one of the above. It tries to infer the required extractor by using the
 *       [DefaultExtractorsFactory] or the [ExtractorsFactory] provided in the constructor.
 *       An [UnrecognizedInputFormatException] is thrown if none of the available extractors can read the stream.
 * </ul>
 */
@Suppress("DEPRECATION")
class DefaultMediaSourceFactory : MediaSourceFactory {

    @Deprecated("Use AdsLoader.Provider instead.")
    interface AdsLoaderProvider : AdsLoader.Provider

    private val delegateFactoryLoader: DelegateFactoryLoader

    private var dataSourceFactory: DataSource.Factory
    private var serverSideAdInsertionMediaSourceFactory: MediaSource.Factory? = null
    private var adsLoaderProvider: AdsLoader.Provider? = null
    private var adViewProvider: AdViewProvider? = null
    private var loadErrorHandlingPolicy: LoadErrorHandlingPolicy? = null
    private var liveTargetOffsetMs: Long = C.TIME_UNSET
    private var liveMinOffsetMs: Long = C.TIME_UNSET
    private var liveMaxOffsetMs: Long = C.TIME_UNSET
    private var liveMinSpeed: Float = C.RATE_UNSET
    private var liveMaxSpeed: Float = C.RATE_UNSET
    private var useProgressiveMediaSourceForSubtitles: Boolean = false

    constructor(context: Context) : this(DefaultDataSource.Factory(context))

    constructor(context: Context, extractorsFactory: ExtractorsFactory) : this(
        DefaultDataSource.Factory(context),
        extractorsFactory,
    )

    constructor(dataSourceFactory: DataSource.Factory) : this(
        dataSourceFactory,
        DefaultExtractorsFactory(),
    )

    constructor(
        dataSourceFactory: DataSource.Factory,
        extractorsFactory: ExtractorsFactory,
    ) {
        this.dataSourceFactory = dataSourceFactory
        delegateFactoryLoader = DelegateFactoryLoader(extractorsFactory)
        delegateFactoryLoader.setDataSourceFactory(dataSourceFactory)
        liveTargetOffsetMs = C.TIME_UNSET
        liveMinOffsetMs = C.TIME_UNSET
        liveMaxOffsetMs = C.TIME_UNSET
        liveMinSpeed = C.RATE_UNSET
        liveMaxSpeed = C.RATE_UNSET
    }

    @CanIgnoreReturnValue
    fun experimentalUseProgressiveMediaSourceForSubtitles(
        useProgressiveMediaSourceForSubtitles: Boolean,
    ): DefaultMediaSourceFactory {
        this.useProgressiveMediaSourceForSubtitles = useProgressiveMediaSourceForSubtitles
        return this
    }

    @CanIgnoreReturnValue
    @Deprecated("Use setLocalAdInsertionComponents instead.")
    fun setAdsLoaderProvider(adsLoaderProvider: AdsLoader.Provider?): DefaultMediaSourceFactory {
        this.adsLoaderProvider = adsLoaderProvider
        return this
    }

    @CanIgnoreReturnValue
    @Deprecated("Use setLocalAdInsertionComponents instead.")
    fun setAdViewProvider(adViewProvider: AdViewProvider?): DefaultMediaSourceFactory {
        this.adViewProvider = adViewProvider
        return this
    }

    @CanIgnoreReturnValue
    fun setLocalAdInsertionComponents(
        adsLoaderProvider: AdsLoader.Provider,
        adViewProvider: AdViewProvider,
    ): DefaultMediaSourceFactory {
        this.adsLoaderProvider = checkNotNull(adsLoaderProvider)
        this.adViewProvider = checkNotNull(adViewProvider)
        return this
    }

    @CanIgnoreReturnValue
    fun clearLocalAdInsertionComponents(): DefaultMediaSourceFactory {
        this.adsLoaderProvider = null
        this.adViewProvider = null
        return this
    }

    @CanIgnoreReturnValue
    fun setDataSourceFactory(dataSourceFactory: DataSource.Factory): DefaultMediaSourceFactory {
        this.dataSourceFactory = dataSourceFactory
        delegateFactoryLoader.setDataSourceFactory(dataSourceFactory)
        return this
    }

    @CanIgnoreReturnValue
    fun setServerSideAdInsertionMediaSourceFactory(
        serverSideAdInsertionMediaSourceFactory: MediaSource.Factory?,
    ): DefaultMediaSourceFactory {
        this.serverSideAdInsertionMediaSourceFactory = serverSideAdInsertionMediaSourceFactory
        return this
    }

    @CanIgnoreReturnValue
    fun setLiveTargetOffsetMs(liveTargetOffsetMs: Long): DefaultMediaSourceFactory {
        this.liveTargetOffsetMs = liveTargetOffsetMs
        return this
    }

    @CanIgnoreReturnValue
    fun setLiveMinOffsetMs(liveMinOffsetMs: Long): DefaultMediaSourceFactory {
        this.liveMinOffsetMs = liveMinOffsetMs
        return this
    }

    @CanIgnoreReturnValue
    fun setLiveMaxOffsetMs(liveMaxOffsetMs: Long): DefaultMediaSourceFactory {
        this.liveMaxOffsetMs = liveMaxOffsetMs
        return this
    }

    @CanIgnoreReturnValue
    fun setLiveMinSpeed(minSpeed: Float): DefaultMediaSourceFactory {
        this.liveMinSpeed = minSpeed
        return this
    }

    @CanIgnoreReturnValue
    fun setLiveMaxSpeed(maxSpeed: Float): DefaultMediaSourceFactory {
        this.liveMaxSpeed = maxSpeed
        return this
    }

    @CanIgnoreReturnValue
    override fun setDrmSessionManagerProvider(
        drmSessionManagerProvider: DrmSessionManagerProvider?,
    ): DefaultMediaSourceFactory {
        val provider = drmSessionManagerProvider!!
        delegateFactoryLoader.setDrmSessionManagerProvider(provider)
        return this
    }

    @CanIgnoreReturnValue
    override fun setLoadErrorHandlingPolicy(
        loadErrorHandlingPolicy: LoadErrorHandlingPolicy?,
    ): DefaultMediaSourceFactory {
        val policy = loadErrorHandlingPolicy!!
        this.loadErrorHandlingPolicy = policy
        delegateFactoryLoader.setLoadErrorHandlingPolicy(policy)
        return this
    }

    @C.ContentType
    override fun getSupportedTypes(): IntArray {
        return delegateFactoryLoader.getSupportedTypes()
    }

    override fun createMediaSource(mediaItem: MediaItem?): MediaSource {
        val validMediaItem = mediaItem!!
        val localConfig = validMediaItem.localConfiguration!!
        val scheme = localConfig.uri.scheme
        if (scheme != null && scheme == C.SSAI_SCHEME) {
            return serverSideAdInsertionMediaSourceFactory!!.createMediaSource(validMediaItem)!!
        }
        @C.ContentType
        val type = Util.inferContentTypeForUriAndMimeType(localConfig.uri, localConfig.mimeType)
        val mediaSourceFactory = delegateFactoryLoader.getMediaSourceFactory(type)
        checkStateNotNull(
            mediaSourceFactory, "No suitable media source factory found for content type: $type",
        )

        val liveConfigurationBuilder = validMediaItem.liveConfiguration.buildUpon()
        if (validMediaItem.liveConfiguration.targetOffsetMs == C.TIME_UNSET) {
            liveConfigurationBuilder.setTargetOffsetMs(liveTargetOffsetMs)
        }
        if (validMediaItem.liveConfiguration.minPlaybackSpeed == C.RATE_UNSET) {
            liveConfigurationBuilder.setMinPlaybackSpeed(liveMinSpeed)
        }
        if (validMediaItem.liveConfiguration.maxPlaybackSpeed == C.RATE_UNSET) {
            liveConfigurationBuilder.setMaxPlaybackSpeed(liveMaxSpeed)
        }
        if (validMediaItem.liveConfiguration.minOffsetMs == C.TIME_UNSET) {
            liveConfigurationBuilder.setMinOffsetMs(liveMinOffsetMs)
        }
        if (validMediaItem.liveConfiguration.maxOffsetMs == C.TIME_UNSET) {
            liveConfigurationBuilder.setMaxOffsetMs(liveMaxOffsetMs)
        }
        val liveConfiguration = liveConfigurationBuilder.build()
        var updatedMediaItem = validMediaItem
        if (liveConfiguration != validMediaItem.liveConfiguration) {
            updatedMediaItem = validMediaItem.buildUpon().setLiveConfiguration(liveConfiguration).build()
        }

        var mediaSource = mediaSourceFactory!!.createMediaSource(updatedMediaItem)!!

        val subtitleConfigurations = updatedMediaItem.localConfiguration!!.subtitleConfigurations
        if (subtitleConfigurations.isNotEmpty()) {
            val mediaSources = arrayOfNulls<MediaSource>(subtitleConfigurations.size + 1)
            mediaSources[0] = mediaSource
            val policy = loadErrorHandlingPolicy
            for (i in subtitleConfigurations.indices) {
                val subtitleConfig = subtitleConfigurations[i]!!
                if (useProgressiveMediaSourceForSubtitles) {
                    val format =
                        Format.Builder()
                            .setSampleMimeType(subtitleConfig.mimeType)
                            .setLanguage(subtitleConfig.language)
                            .setSelectionFlags(subtitleConfig.selectionFlags)
                            .setRoleFlags(subtitleConfig.roleFlags)
                            .setLabel(subtitleConfig.label)
                            .setId(subtitleConfig.id)
                            .build()
                    val extractorsFactory = object : ExtractorsFactory {
                        override fun createExtractors(): Array<Extractor?> {
                            return arrayOf(
                                if (SubtitleDecoderFactory.DEFAULT.supportsFormat(format)) {
                                    SubtitleExtractor(SubtitleDecoderFactory.DEFAULT.createDecoder(format), format)
                                } else {
                                    UnknownSubtitlesExtractor(format)
                                },
                            )
                        }
                    }
                    val progressiveMediaSourceFactory =
                        ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory)
                    if (policy != null) {
                        progressiveMediaSourceFactory.setLoadErrorHandlingPolicy(policy)
                    }
                    mediaSources[i + 1] =
                        progressiveMediaSourceFactory.createMediaSource(
                            MediaItem.fromUri(subtitleConfig.uri.toString()),
                        )
                } else {
                    val singleSampleMediaSourceFactory =
                        SingleSampleMediaSource.Factory(dataSourceFactory)
                    if (policy != null) {
                        singleSampleMediaSourceFactory.setLoadErrorHandlingPolicy(policy)
                    }
                    mediaSources[i + 1] =
                        singleSampleMediaSourceFactory.createMediaSource(
                            subtitleConfig, /* durationUs= */ C.TIME_UNSET,
                        )
                }
            }

            @Suppress("UNCHECKED_CAST")
            mediaSource = MergingMediaSource(*(mediaSources as Array<MediaSource>))
        }
        return maybeWrapWithAdsMediaSource(updatedMediaItem, maybeClipMediaSource(updatedMediaItem, mediaSource))
    }

    private fun maybeWrapWithAdsMediaSource(mediaItem: MediaItem, mediaSource: MediaSource): MediaSource {
        val localConfiguration = mediaItem.localConfiguration!!
        val adsConfiguration = localConfiguration.adsConfiguration ?: return mediaSource
        val localAdsLoaderProvider = adsLoaderProvider
        val localAdViewProvider = adViewProvider
        if (localAdsLoaderProvider == null || localAdViewProvider == null) {
            Log.w(
                TAG,
                "Playing media without ads. Configure ad support by calling setAdsLoaderProvider and" +
                    " setAdViewProvider.",
            )
            return mediaSource
        }
        val adsLoader = localAdsLoaderProvider.getAdsLoader(adsConfiguration)
        if (adsLoader == null) {
            Log.w(TAG, "Playing media without ads, as no AdsLoader was provided.")
            return mediaSource
        }
        val adsId: Any = adsConfiguration.adsId ?: ImmutableList.of<Any>(
            mediaItem.mediaId, localConfiguration.uri, adsConfiguration.adTagUri,
        )
        return AdsMediaSource(
            mediaSource,
            DataSpec(adsConfiguration.adTagUri),
            adsId,
            this,
            adsLoader,
            localAdViewProvider,
        )
    }

    private class DelegateFactoryLoader(private val extractorsFactory: ExtractorsFactory) {
        private val mediaSourceFactorySuppliers: MutableMap<Int, Supplier<MediaSource.Factory>?> = HashMap()
        private val supportedTypes: MutableSet<Int> = HashSet()
        private val mediaSourceFactories: MutableMap<Int, MediaSource.Factory> = HashMap()

        private var dataSourceFactory: DataSource.Factory? = null
        private var drmSessionManagerProvider: DrmSessionManagerProvider? = null
        private var loadErrorHandlingPolicy: LoadErrorHandlingPolicy? = null

        @C.ContentType
        fun getSupportedTypes(): IntArray {
            ensureAllSuppliersAreLoaded()
            return Ints.toArray(supportedTypes)
        }

        fun getMediaSourceFactory(@C.ContentType contentType: Int): MediaSource.Factory? {
            var mediaSourceFactory = mediaSourceFactories[contentType]
            if (mediaSourceFactory != null) {
                return mediaSourceFactory
            }
            val mediaSourceFactorySupplier = maybeLoadSupplier(contentType) ?: return null

            mediaSourceFactory = mediaSourceFactorySupplier.get()
            if (drmSessionManagerProvider != null) {
                mediaSourceFactory.setDrmSessionManagerProvider(drmSessionManagerProvider!!)
            }
            if (loadErrorHandlingPolicy != null) {
                mediaSourceFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy!!)
            }
            mediaSourceFactories[contentType] = mediaSourceFactory
            return mediaSourceFactory
        }

        fun setDataSourceFactory(dataSourceFactory: DataSource.Factory) {
            if (dataSourceFactory != this.dataSourceFactory) {
                this.dataSourceFactory = dataSourceFactory
                mediaSourceFactorySuppliers.clear()
                mediaSourceFactories.clear()
            }
        }

        fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider) {
            this.drmSessionManagerProvider = drmSessionManagerProvider
            for (mediaSourceFactory in mediaSourceFactories.values) {
                mediaSourceFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
            }
        }

        fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy) {
            this.loadErrorHandlingPolicy = loadErrorHandlingPolicy
            for (mediaSourceFactory in mediaSourceFactories.values) {
                mediaSourceFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            }
        }

        private fun ensureAllSuppliersAreLoaded() {
            maybeLoadSupplier(C.CONTENT_TYPE_DASH)
            maybeLoadSupplier(C.CONTENT_TYPE_SS)
            maybeLoadSupplier(C.CONTENT_TYPE_HLS)
            maybeLoadSupplier(C.CONTENT_TYPE_RTSP)
            maybeLoadSupplier(C.CONTENT_TYPE_OTHER)
        }

        private fun maybeLoadSupplier(@C.ContentType contentType: Int): Supplier<MediaSource.Factory>? {
            if (mediaSourceFactorySuppliers.containsKey(contentType)) {
                return mediaSourceFactorySuppliers[contentType]
            }

            var mediaSourceFactorySupplier: Supplier<MediaSource.Factory>? = null
            val localDataSourceFactory = dataSourceFactory!!
            try {
                val clazz: Class<out MediaSource.Factory>
                when (contentType) {
                    C.CONTENT_TYPE_DASH -> {
                        clazz = Class.forName("com.google.android.exoplayer2.source.dash.DashMediaSource\$Factory")
                            .asSubclass(MediaSource.Factory::class.java)
                        mediaSourceFactorySupplier = Supplier { newInstance(clazz, localDataSourceFactory) }
                    }
                    C.CONTENT_TYPE_SS -> {
                        clazz = Class.forName("com.google.android.exoplayer2.source.smoothstreaming.SsMediaSource\$Factory")
                            .asSubclass(MediaSource.Factory::class.java)
                        mediaSourceFactorySupplier = Supplier { newInstance(clazz, localDataSourceFactory) }
                    }
                    C.CONTENT_TYPE_HLS -> {
                        clazz = Class.forName("com.google.android.exoplayer2.source.hls.HlsMediaSource\$Factory")
                            .asSubclass(MediaSource.Factory::class.java)
                        mediaSourceFactorySupplier = Supplier { newInstance(clazz, localDataSourceFactory) }
                    }
                    C.CONTENT_TYPE_RTSP -> {
                        clazz = Class.forName("com.google.android.exoplayer2.source.rtsp.RtspMediaSource\$Factory")
                            .asSubclass(MediaSource.Factory::class.java)
                        mediaSourceFactorySupplier = Supplier { newInstance(clazz) }
                    }
                    C.CONTENT_TYPE_OTHER -> {
                        mediaSourceFactorySupplier = Supplier {
                            ProgressiveMediaSource.Factory(localDataSourceFactory, extractorsFactory)
                        }
                    }
                }
            } catch (e: ClassNotFoundException) {
                // Expected if the app was built without the specific module.
            }
            mediaSourceFactorySuppliers[contentType] = mediaSourceFactorySupplier
            if (mediaSourceFactorySupplier != null) {
                supportedTypes.add(contentType)
            }
            return mediaSourceFactorySupplier
        }
    }

    private class UnknownSubtitlesExtractor(private val format: Format) : Extractor {
        override fun sniff(input: ExtractorInput?): Boolean {
            return true
        }

        override fun init(output: ExtractorOutput?) {
            val trackOutput = output!!.track(/* id= */ 0, C.TRACK_TYPE_TEXT)
            output.seekMap(SeekMap.Unseekable(C.TIME_UNSET))
            output.endTracks()
            trackOutput!!.format(
                format
                    .buildUpon()
                    .setSampleMimeType(MimeTypes.TEXT_UNKNOWN)
                    .setCodecs(format.sampleMimeType)
                    .build(),
            )
        }

        @Throws(IOException::class)
        override fun read(input: ExtractorInput?, seekPosition: PositionHolder?): Int {
            val skipResult = input!!.skip(Int.MAX_VALUE)
            if (skipResult == C.RESULT_END_OF_INPUT) {
                return Extractor.RESULT_END_OF_INPUT
            }
            return Extractor.RESULT_CONTINUE
        }

        override fun seek(position: Long, timeUs: Long) {}

        override fun release() {}
    }

    companion object {
        private const val TAG = "DMediaSourceFactory"

        private fun maybeClipMediaSource(mediaItem: MediaItem, mediaSource: MediaSource): MediaSource {
            if (mediaItem.clippingConfiguration.startPositionMs == 0L &&
                mediaItem.clippingConfiguration.endPositionMs == C.TIME_END_OF_SOURCE &&
                !mediaItem.clippingConfiguration.relativeToDefaultPosition
            ) {
                return mediaSource
            }
            return ClippingMediaSource(
                mediaSource,
                Util.msToUs(mediaItem.clippingConfiguration.startPositionMs),
                Util.msToUs(mediaItem.clippingConfiguration.endPositionMs),
                /* enableInitialDiscontinuity= */ !mediaItem.clippingConfiguration.startsAtKeyFrame,
                /* allowDynamicClippingUpdates= */ mediaItem.clippingConfiguration.relativeToLiveWindow,
                mediaItem.clippingConfiguration.relativeToDefaultPosition,
            )
        }

        private fun newInstance(
            clazz: Class<out MediaSource.Factory>,
            dataSourceFactory: DataSource.Factory,
        ): MediaSource.Factory {
            return try {
                clazz.getConstructor(DataSource.Factory::class.java).newInstance(dataSourceFactory)
            } catch (e: Exception) {
                throw IllegalStateException(e)
            }
        }

        private fun newInstance(clazz: Class<out MediaSource.Factory>): MediaSource.Factory {
            return try {
                clazz.getConstructor().newInstance()
            } catch (e: Exception) {
                throw IllegalStateException(e)
            }
        }
    }
}
