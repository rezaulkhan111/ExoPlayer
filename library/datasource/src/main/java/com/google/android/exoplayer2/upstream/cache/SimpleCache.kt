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

import android.os.ConditionVariable
import androidx.annotation.WorkerThread
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.database.DatabaseIOException
import com.google.android.exoplayer2.database.DatabaseProvider
import com.google.android.exoplayer2.upstream.cache.Cache.CacheException
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.Util
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.ArrayList
import java.util.HashMap
import java.util.HashSet
import java.util.NavigableSet
import java.util.Random
import java.util.TreeSet

/**
 * A [Cache] implementation that maintains an in-memory representation.
 *
 * <p>Only one instance of SimpleCache is allowed for a given directory at a given time.
 */
class SimpleCache private constructor(
    private val cacheDir: File,
    private val evictor: CacheEvictor,
    private val contentIndex: CachedContentIndex,
    private val fileIndex: CacheFileMetadataIndex?
) : Cache {

  private val listeners: HashMap<String, ArrayList<Cache.Listener>> = HashMap()
  private val random: Random = Random()
  private val touchCacheSpans: Boolean = evictor.requiresCacheSpanTouches()

  private var uid: Long = 0
  private var totalSpace: Long = 0
  private var released: Boolean = false
  private var initializationException: CacheException? = null

  @Deprecated("Use a constructor that takes a DatabaseProvider for improved performance.")
  @Suppress("DEPRECATION")
  constructor(cacheDir: File, evictor: CacheEvictor) : this(cacheDir, evictor, null, false)

  @Deprecated("Use a constructor that takes a DatabaseProvider for improved performance.")
  @Suppress("DEPRECATION")
  constructor(cacheDir: File, evictor: CacheEvictor, secretKey: ByteArray?) : this(
      cacheDir, evictor, secretKey, secretKey != null
  )

  @Deprecated("Use a constructor that takes a DatabaseProvider for improved performance.")
  @Suppress("DEPRECATION")
  constructor(
      cacheDir: File,
      evictor: CacheEvictor,
      secretKey: ByteArray?,
      encrypt: Boolean
  ) : this(
      cacheDir,
      evictor,
      /* databaseProvider= */ null,
      secretKey,
      encrypt,
      /* preferLegacyIndex= */ true
  )

  constructor(
      cacheDir: File,
      evictor: CacheEvictor,
      databaseProvider: DatabaseProvider
  ) : this(
      cacheDir,
      evictor,
      databaseProvider,
      /* legacyIndexSecretKey= */ null,
      /* legacyIndexEncrypt= */ false,
      /* preferLegacyIndex= */ false
  )

  constructor(
      cacheDir: File,
      evictor: CacheEvictor,
      databaseProvider: DatabaseProvider?,
      legacyIndexSecretKey: ByteArray?,
      legacyIndexEncrypt: Boolean,
      preferLegacyIndex: Boolean
  ) : this(
      cacheDir,
      evictor,
      CachedContentIndex(
          databaseProvider,
          cacheDir,
          legacyIndexSecretKey,
          legacyIndexEncrypt,
          preferLegacyIndex
      ),
      if (databaseProvider != null && !preferLegacyIndex)
        CacheFileMetadataIndex(databaseProvider)
      else null
  ) {
    checkState(lockFolder(cacheDir), "Another SimpleCache instance uses the folder: $cacheDir")

    val conditionVariable = ConditionVariable()
    object : Thread("ExoPlayer:SimpleCacheInit") {
      override fun run() {
        synchronized(this@SimpleCache) {
          conditionVariable.open()
          initialize()
          this@SimpleCache.evictor.onCacheInitialized()
        }
      }
    }.start()

    conditionVariable.block()
  }

  @Synchronized
  @Throws(CacheException::class)
  fun checkFullyInitialized() {
    initializationException?.let { throw it }
  }

  @Synchronized
  override fun getUid(): Long {
    return uid
  }

  @Synchronized
  override fun release() {
    if (released) {
      return
    }
    listeners.clear()
    removeStaleSpans()
    try {
      contentIndex.store()
    } catch (e: IOException) {
      Log.e(TAG, "Storing index file failed", e)
    } finally {
      unlockFolder(cacheDir)
      released = true
    }
  }

  @Synchronized
  override fun addListener(key: String?, listener: Cache.Listener?): NavigableSet<CacheSpan?>? {
    checkState(!released)
    val k = checkNotNull(key)!!
    val l = checkNotNull(listener)!!
    var keyListeners = listeners[k]
    if (keyListeners == null) {
      keyListeners = ArrayList()
      listeners[k] = keyListeners
    }
    keyListeners.add(l)
    return getCachedSpans(k)
  }

  @Synchronized
  override fun removeListener(key: String?, listener: Cache.Listener?) {
    if (released) {
      return
    }
    val keyListeners = listeners[key]
    if (keyListeners != null) {
      keyListeners.remove(listener)
      if (keyListeners.isEmpty()) {
        listeners.remove(key)
      }
    }
  }

  @Synchronized
  override fun getCachedSpans(key: String?): NavigableSet<CacheSpan?>? {
    checkState(!released)
    val cachedContent = contentIndex.get(key!!)
    return if (cachedContent == null || cachedContent.isEmpty) {
      TreeSet()
    } else {
      TreeSet<CacheSpan?>(cachedContent.getSpans())
    }
  }

  @Synchronized
  override fun getKeys(): Set<String> {
    checkState(!released)
    return HashSet<String>(contentIndex.getKeys())
  }

  @Synchronized
  override fun getCacheSpace(): Long {
    checkState(!released)
    return totalSpace
  }

  @Synchronized
  @Throws(InterruptedException::class, CacheException::class)
  override fun startReadWrite(key: String?, position: Long, length: Long): CacheSpan? {
    checkState(!released)
    checkFullyInitialized()
    val specKey = key!!
    while (true) {
      val span = startReadWriteNonBlocking(specKey, position, length)
      if (span != null) {
        return span
      }
      (this as java.lang.Object).wait()
    }
  }

  @Synchronized
  @Throws(CacheException::class)
  override fun startReadWriteNonBlocking(key: String?, position: Long, length: Long): CacheSpan? {
    checkState(!released)
    checkFullyInitialized()
    val specKey = key!!
    val cachedContent = contentIndex.getOrAdd(specKey)
    val span = cachedContent.getSpan(position, length)
    if (span.isCached) {
      return touchSpan(specKey, span)
    } else {
      if (cachedContent.lockRange(position, span.length)) {
        return span
      }
    }
    return null
  }

  @Synchronized
  @Throws(CacheException::class)
  override fun startFile(key: String?, position: Long, length: Long): File? {
    checkState(!released)
    checkFullyInitialized()
    val cachedContent = checkNotNull(contentIndex.get(key!!))!!
    checkState(cachedContent.isFullyLocked(position, length))
    if (!cacheDir.exists()) {
      cacheDir.mkdirs()
      removeStaleSpans()
    }
    evictor.onStartFile(this, key, position, length)
    val fileDir = File(cacheDir, (random.nextInt(SUBDIRECTORY_COUNT)).toString())
    if (!fileDir.exists()) {
      fileDir.mkdirs()
    }
    val now = System.currentTimeMillis()
    return SimpleCacheSpan.getCacheFile(fileDir, cachedContent.id, position, now)
  }

  @Synchronized
  @Throws(CacheException::class)
  override fun commitFile(file: File?, length: Long) {
    val f = file ?: return
    checkState(!released)
    if (!f.exists()) {
      return
    }
    if (length == 0L) {
      f.delete()
      return
    }
    val span = checkNotNull(SimpleCacheSpan.createCacheEntry(f, length, contentIndex))!!
    val cachedContent = checkNotNull(contentIndex.get(span.key))!!
    checkState(cachedContent.isFullyLocked(span.position, span.length))
    val contentLength = ContentMetadata.getContentLength(cachedContent.metadata)
    if (contentLength != C.LENGTH_UNSET.toLong()) {
      checkState(span.position + span.length <= contentLength)
    }
    if (fileIndex != null) {
      val fileName = f.name
      try {
        fileIndex.set(fileName, span.length, span.lastTouchTimestamp)
      } catch (e: IOException) {
        throw CacheException(e)
      }
    }
    addSpan(span)
    try {
      contentIndex.store()
    } catch (e: IOException) {
      throw CacheException(e)
    }
    (this as java.lang.Object).notifyAll()
  }

  @Synchronized
  override fun releaseHoleSpan(holeSpan: CacheSpan?) {
    checkState(!released)
    val cachedContent = contentIndex.get(holeSpan!!.key)
    checkNotNull(cachedContent)
    cachedContent!!.unlockRange(holeSpan.position)
    contentIndex.maybeRemove(cachedContent.key)
    (this as java.lang.Object).notifyAll()
  }

  @Synchronized
  override fun removeResource(key: String?) {
    checkState(!released)
    for (span in getCachedSpans(key) ?: emptySet()) {
      if (span != null) {
        removeSpanInternal(span)
      }
    }
  }

  @Synchronized
  override fun removeSpan(span: CacheSpan?) {
    checkState(!released)
    removeSpanInternal(span!!)
  }

  @Synchronized
  override fun isCached(key: String?, position: Long, length: Long): Boolean {
    checkState(!released)
    val cachedContent = contentIndex.get(key!!)
    return cachedContent != null && cachedContent.getCachedBytesLength(position, length) >= length
  }

  @Synchronized
  override fun getCachedLength(key: String?, position: Long, length: Long): Long {
    checkState(!released)
    val cachedContent = contentIndex.get(key!!)
    return cachedContent?.getCachedBytesLength(position, length) ?: -length
  }

  @Synchronized
  override fun getCachedBytes(key: String?, position: Long, length: Long): Long {
    return getCachedLength(key, position, length)
  }

  @Synchronized
  @Throws(CacheException::class)
  override fun applyContentMetadataMutations(key: String?, mutations: ContentMetadataMutations?) {
    checkState(!released)
    checkFullyInitialized()
    val k = key!!
    contentIndex.applyContentMetadataMutations(k, mutations!!)
    try {
      contentIndex.store()
    } catch (e: IOException) {
      throw CacheException(e)
    }
  }

  @Synchronized
  override fun getContentMetadata(key: String?): ContentMetadata {
    checkState(!released)
    return contentIndex.getContentMetadata(key!!)
  }

  private fun initialize() {
    if (!cacheDir.exists()) {
      if (!cacheDir.mkdirs()) {
        val message = "Failed to create cache directory: $cacheDir"
        Log.e(TAG, message)
        initializationException = CacheException(message)
        return
      }
    }

    val files = cacheDir.listFiles()
    if (files == null) {
      val message = "Failed to list cache directory files: $cacheDir"
      Log.e(TAG, message)
      initializationException = CacheException(message)
      return
    }

    uid = loadUid(files)
    if (uid == C.TIME_UNSET) {
      try {
        uid = createUid(cacheDir)
      } catch (e: IOException) {
        val message = "Failed to create cache UID: $cacheDir"
        Log.e(TAG, message, e)
        initializationException = CacheException(message, e)
        return
      }
    }

    try {
      contentIndex.initialize(uid)
      fileIndex?.initialize(uid)
    } catch (e: IOException) {
      val message = "Failed to initialize cache indices: $cacheDir"
      Log.e(TAG, message, e)
      initializationException = CacheException(message, e)
      return
    }

    val fileMetadata = loadFileMetadata()
    loadDirectory(cacheDir, /* isRoot= */ true, files, fileMetadata)
    fileIndex?.removeAll(fileMetadata.keys)

    try {
      contentIndex.store()
    } catch (e: IOException) {
      Log.e(TAG, "Failed to store index: $cacheDir", e)
    }
  }

  private fun loadFileMetadata(): Map<String, CacheFileMetadata> {
    val fIndex = fileIndex ?: return emptyMap()
    return try {
      fIndex.getAll()
    } catch (e: DatabaseIOException) {
      Log.e(TAG, "Failed to load file metadata", e)
      emptyMap()
    }
  }

  private fun loadDirectory(
      directory: File,
      isRoot: Boolean,
      files: Array<File>?,
      fileMetadata: Map<String, CacheFileMetadata>
  ) {
    if (files == null || files.isEmpty()) {
      if (!isRoot) {
        directory.delete()
      }
      return
    }

    for (file in files) {
      if (file.isDirectory) {
        loadDirectory(file, /* isRoot= */ false, file.listFiles(), fileMetadata)
      } else {
        val fileName = file.name
        if (isRoot && fileName.endsWith(UID_FILE_SUFFIX)) {
          continue
        }

        var span: SimpleCacheSpan? = null
        if (fileMetadata.isNotEmpty()) {
          val metadata = fileMetadata[fileName]
          if (metadata != null) {
            span = SimpleCacheSpan.createCacheEntry(file, metadata.length, metadata.lastTouchTimestamp, contentIndex)
          }
        }
        if (span == null) {
          span = SimpleCacheSpan.createCacheEntry(file, C.LENGTH_UNSET.toLong(), contentIndex)
        }
        if (span != null) {
          addSpan(span)
        } else {
          file.delete()
        }
      }
    }
  }

  private fun touchSpan(key: String, span: SimpleCacheSpan): SimpleCacheSpan {
    if (!touchCacheSpans) {
      return span
    }
    val fileName = checkNotNull(span.file)!!.name
    val now = System.currentTimeMillis()
    var updateFile = false
    val fIndex = fileIndex
    if (fIndex != null) {
      try {
        fIndex.set(fileName, span.length, now)
      } catch (e: IOException) {
        Log.w(TAG, "Failed to update index with new touch timestamp.")
      }
    } else {
      updateFile = true
    }
    val cachedContent = contentIndex.get(key)!!
    val newSpan = cachedContent.setLastTouchTimestamp(span, now, updateFile)
    notifySpanTouched(span, newCacheSpan = newSpan)
    return newSpan
  }

  private fun addSpan(span: SimpleCacheSpan) {
    val cachedContent = contentIndex.getOrAdd(span.key)
    cachedContent.addSpan(span)
    totalSpace += span.length
    notifySpanAdded(span)
  }

  private fun removeSpanInternal(span: CacheSpan) {
    val cachedContent = contentIndex.get(span.key) ?: return
    if (cachedContent.removeSpan(span)) {
      totalSpace -= span.length
      if (fileIndex != null) {
        val fileName = checkNotNull(span.file)!!.name
        try {
          fileIndex.remove(fileName)
        } catch (e: IOException) {
          Log.w(TAG, "Failed to remove file index entry for: $fileName")
        }
      }
      contentIndex.maybeRemove(cachedContent.key)
      notifySpanRemoved(span)
    }
  }

  private fun removeStaleSpans() {
    val spansToBeRemoved = ArrayList<CacheSpan>()
    for (cachedContent in contentIndex.getAll()) {
      for (span in cachedContent.getSpans()) {
        if (!span.file!!.exists()) {
          spansToBeRemoved.add(span)
        }
      }
    }
    for (i in 0 until spansToBeRemoved.size) {
      removeSpanInternal(spansToBeRemoved[i])
    }
  }

  private fun notifySpanRemoved(span: CacheSpan) {
    val keyListeners = listeners[span.key] ?: return
    for (i in keyListeners.indices.reversed()) {
      keyListeners[i].onSpanRemoved(this, span)
    }
    evictor.onSpanRemoved(this, span)
  }

  private fun notifySpanAdded(span: SimpleCacheSpan) {
    val keyListeners = listeners[span.key] ?: return
    for (i in keyListeners.indices.reversed()) {
      keyListeners[i].onSpanAdded(this, span)
    }
    evictor.onSpanAdded(this, span)
  }

  private fun notifySpanTouched(oldSpan: SimpleCacheSpan, newCacheSpan: CacheSpan) {
    val keyListeners = listeners[oldSpan.key] ?: return
    for (i in keyListeners.indices.reversed()) {
      keyListeners[i].onSpanTouched(this, oldSpan, newCacheSpan)
    }
    evictor.onSpanTouched(this, oldSpan, newCacheSpan)
  }

  companion object {
    private const val TAG = "SimpleCache"
    private const val SUBDIRECTORY_COUNT = 10
    private const val UID_FILE_SUFFIX = ".uid"
    private val lockedCacheDirs = HashSet<File>()

    @Synchronized
    @JvmStatic
    fun isCacheFolderLocked(cacheFolder: File): Boolean {
      return lockedCacheDirs.contains(cacheFolder.absoluteFile)
    }

    @WorkerThread
    @JvmStatic
    fun delete(cacheDir: File, databaseProvider: DatabaseProvider?) {
      if (!cacheDir.exists()) {
        return
      }

      val files = cacheDir.listFiles()
      if (files == null) {
        cacheDir.delete()
        return
      }

      if (databaseProvider != null) {
        val uid = loadUid(files)
        if (uid != C.TIME_UNSET) {
          try {
            CacheFileMetadataIndex.delete(databaseProvider, uid)
          } catch (e: DatabaseIOException) {
            Log.w(TAG, "Failed to delete file metadata: $uid")
          }
          try {
            CachedContentIndex.delete(databaseProvider, uid)
          } catch (e: DatabaseIOException) {
            Log.w(TAG, "Failed to delete file metadata: $uid")
          }
        }
      }

      Util.recursiveDelete(cacheDir)
    }

    @Synchronized
    private fun lockFolder(cacheDir: File): Boolean {
      return lockedCacheDirs.add(cacheDir.absoluteFile)
    }

    @Synchronized
    private fun unlockFolder(cacheDir: File) {
      lockedCacheDirs.remove(cacheDir.absoluteFile)
    }

    private fun loadUid(files: Array<File>): Long {
      val count = files.size
      for (i in 0 until count) {
        val file = files[i]
        val fileName = file.name
        if (fileName.endsWith(UID_FILE_SUFFIX)) {
          try {
            return parseUid(fileName)
          } catch (e: NumberFormatException) {
            Log.e(TAG, "Malformed UID file: $file")
            file.delete()
          }
        }
      }
      return C.TIME_UNSET
    }

    @Throws(IOException::class)
    private fun createUid(directory: File): Long {
      val randomUid = SecureRandom().nextLong()
      val uid = if (randomUid == C.TIME_UNSET) 1L else Math.abs(randomUid)
      val hexUid = java.lang.Long.toString(uid, 16)
      val uidFile = File(directory, hexUid + UID_FILE_SUFFIX)
      if (!uidFile.createNewFile()) {
        throw IOException("Failed to create UID file: $uidFile")
      }
      return uid
    }

    private fun parseUid(fileName: String): Long {
      return java.lang.Long.parseLong(fileName.substring(0, fileName.indexOf('.')), 16)
    }
  }
}
