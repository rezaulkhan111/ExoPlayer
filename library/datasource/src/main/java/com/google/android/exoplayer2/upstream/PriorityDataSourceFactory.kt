/*
 * Copyright (C) 2017 The Android Open Source Project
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

import com.google.android.exoplayer2.util.PriorityTaskManager

/**
 * @deprecated Use [PriorityDataSource.Factory].
 */
@Deprecated("Use PriorityDataSource.Factory.")
class PriorityDataSourceFactory(
    private val upstreamFactory: DataSource.Factory,
    private val priorityTaskManager: PriorityTaskManager,
    private val priority: Int
) : DataSource.Factory {

  override fun createDataSource(): PriorityDataSource {
    return PriorityDataSource(
        upstreamFactory.createDataSource()!!, priorityTaskManager, priority)
  }
}
