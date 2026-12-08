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

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ParserException
import com.google.android.exoplayer2.source.LoadEventInfo
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Util
import java.io.IOException
import java.io.InputStream

/**
 * A [Loader.Loadable] for objects that can be parsed from binary data using a [Parser].
 *
 * @param <T> The type of the object being loaded.
 */
class ParsingLoadable<T>(
    dataSource: DataSource,
    @JvmField val dataSpec: DataSpec,
    @JvmField val type: Int,
    private val parser: Parser<out T>,
) : Loader.Loadable {

    /** Parses an object from loaded data. */
    fun interface Parser<T> {
        /**
         * Parses an object from a response.
         *
         * @param uri The source [Uri] of the response, after any redirection.
         * @param inputStream An [InputStream] from which the response data can be read.
         * @return The parsed object.
         * @throws ParserException If an error occurs parsing the data.
         * @throws IOException If an error occurs reading data from the stream.
         */
        @Throws(IOException::class)
        fun parse(uri: Uri, inputStream: InputStream): T
    }

    /** Identifies the load task for this loadable. */
    @JvmField
    val loadTaskId: Long = LoadEventInfo.getNewId()

    private val dataSource: StatsDataSource = StatsDataSource(dataSource)

    @Volatile
    private var result: T? = null

    /**
     * @param dataSource A [DataSource] to use when loading the data.
     * @param uri The [Uri] from which the object should be loaded.
     * @param type See [type].
     * @param parser Parses the object from the response.
     */
    constructor(
        dataSource: DataSource,
        uri: Uri,
        type: Int,
        parser: Parser<out T>,
    ) : this(
        dataSource,
        DataSpec.Builder().setUri(uri).setFlags(DataSpec.FLAG_ALLOW_GZIP).build(),
        type,
        parser,
    )

    /** Returns the loaded object, or null if an object has not been loaded. */
    fun getResult(): T? {
        return result
    }

    /**
     * Returns the number of bytes loaded. In the case that the network response was compressed, the
     * value returned is the size of the data *after* decompression. Must only be called after
     * the load completed, failed, or was canceled.
     */
    fun bytesLoaded(): Long {
        return dataSource.bytesRead
    }

    /**
     * Returns the [Uri] from which data was read. If redirection occurred, this is the
     * redirected uri. Must only be called after the load completed, failed, or was canceled.
     */
    fun getUri(): Uri {
        return dataSource.lastOpenedUri
    }

    /**
     * Returns the response headers associated with the load. Must only be called after the load
     * completed, failed, or was canceled.
     */
    fun getResponseHeaders(): Map<String, List<String>> {
        return dataSource.lastResponseHeaders
    }

    override fun cancelLoad() {
        // Do nothing.
    }

    @Throws(IOException::class)
    override fun load() {
        // We always load from the beginning, so reset bytesRead to 0.
        dataSource.resetBytesRead()
        val inputStream = DataSourceInputStream(dataSource, dataSpec)
        try {
            inputStream.open()
            val dataSourceUri = Assertions.checkNotNull(dataSource.getUri())!!
            result = parser.parse(dataSourceUri, inputStream)
        } finally {
            Util.closeQuietly(inputStream)
        }
    }

    companion object {
        /**
         * Loads a single parsable object.
         *
         * @param dataSource The [DataSource] through which the object should be read.
         * @param parser The [Parser] to parse the object from the response.
         * @param uri The [Uri] of the object to read.
         * @param type The type of the data. One of the [C] `DATA_TYPE_*` constants.
         * @return The parsed object
         * @throws IOException Thrown if there is an error while loading or parsing.
         */
        @JvmStatic
        @Throws(IOException::class)
        fun <T> load(
            dataSource: DataSource,
            parser: Parser<out T>,
            uri: Uri,
            type: Int,
        ): T {
            val loadable = ParsingLoadable(dataSource, uri, type, parser)
            loadable.load()
            return Assertions.checkNotNull(loadable.getResult())!!
        }

        /**
         * Loads a single parsable object.
         *
         * @param dataSource The [DataSource] through which the object should be read.
         * @param parser The [Parser] to parse the object from the response.
         * @param dataSpec The [DataSpec] of the object to read.
         * @param type The type of the data. One of the [C] `DATA_TYPE_*` constants.
         * @return The parsed object
         * @throws IOException Thrown if there is an error while loading or parsing.
         */
        @JvmStatic
        @Throws(IOException::class)
        fun <T> load(
            dataSource: DataSource,
            parser: Parser<out T>,
            dataSpec: DataSpec,
            type: Int,
        ): T {
            val loadable = ParsingLoadable(dataSource, dataSpec, type, parser)
            loadable.load()
            return Assertions.checkNotNull(loadable.getResult())!!
        }
    }
}
