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

import android.content.Context

/**
 * @deprecated Use [DefaultDataSource.Factory] instead.
 */
@Deprecated("Use DefaultDataSource.Factory instead.")
class DefaultDataSourceFactory : DataSource.Factory {

  private val context: Context
  private val listener: TransferListener?
  private val baseDataSourceFactory: DataSource.Factory

  /**
   * Creates an instance.
   *
   * @param context A context.
   */
  constructor(context: Context) : this(context, /* userAgent= */ null as String?, /* listener= */ null)

  /**
   * Creates an instance.
   *
   * @param context A context.
   * @param userAgent The user agent that will be used when requesting remote data.
   */
  constructor(context: Context, userAgent: String?) : this(context, userAgent, /* listener= */ null)

  /**
   * Creates an instance.
   *
   * @param context A context.
   * @param userAgent The user agent that will be used when requesting remote data.
   * @param listener An optional listener.
   */
  constructor(
      context: Context,
      userAgent: String?,
      listener: TransferListener?
  ) : this(context, listener, DefaultHttpDataSource.Factory().setUserAgent(userAgent))

  /**
   * Creates an instance.
   *
   * @param context A context.
   * @param baseDataSourceFactory A [DataSource.Factory] to be used to create a base [DataSource].
   */
  constructor(context: Context, baseDataSourceFactory: DataSource.Factory) : this(
      context,
      /* listener= */ null,
      baseDataSourceFactory
  )

  /**
   * Creates an instance.
   *
   * @param context A context.
   * @param listener An optional listener.
   * @param baseDataSourceFactory A [DataSource.Factory] to be used to create a base [DataSource].
   */
  constructor(
      context: Context,
      listener: TransferListener?,
      baseDataSourceFactory: DataSource.Factory
  ) {
    this.context = context.applicationContext
    this.listener = listener
    this.baseDataSourceFactory = baseDataSourceFactory
  }

  override fun createDataSource(): DefaultDataSource {
    val dataSource = DefaultDataSource(context, baseDataSourceFactory.createDataSource()!!)
    if (listener != null) {
      dataSource.addTransferListener(listener)
    }
    return dataSource
  }
}
