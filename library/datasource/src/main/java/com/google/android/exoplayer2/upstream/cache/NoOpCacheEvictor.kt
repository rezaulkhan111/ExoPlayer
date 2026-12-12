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
package com.google.android.exoplayer2.upstream.cache

/**
 * Evictor that doesn't ever evict cache files.
 */
class NoOpCacheEvictor : CacheEvictor {

  override fun requiresCacheSpanTouches(): Boolean {
    return false
  }

  override fun onCacheInitialized() {
    // Do nothing.
  }

  override fun onStartFile(cache: Cache?, key: String?, position: Long, length: Long) {
    // Do nothing.
  }

  override fun onSpanAdded(cache: Cache?, span: CacheSpan?) {
    // Do nothing.
  }

  override fun onSpanRemoved(cache: Cache?, span: CacheSpan?) {
    // Do nothing.
  }

  override fun onSpanTouched(cache: Cache?, oldSpan: CacheSpan?, newSpan: CacheSpan?) {
    // Do nothing.
  }
}
