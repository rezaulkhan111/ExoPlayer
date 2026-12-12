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

import android.annotation.SuppressLint
import android.content.ContentValues
import android.database.Cursor
import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.util.SparseArray
import android.util.SparseBooleanArray
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import com.google.android.exoplayer2.database.DatabaseIOException
import com.google.android.exoplayer2.database.DatabaseProvider
import com.google.android.exoplayer2.database.VersionTable
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.AtomicFile
import com.google.android.exoplayer2.util.Util
import com.google.android.exoplayer2.util.Util.castNonNull
import com.google.common.collect.ImmutableSet
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.InvalidAlgorithmParameterException
import java.security.InvalidKeyException
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import java.util.Arrays
import java.util.Collections
import java.util.HashMap
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.NoSuchPaddingException
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.min

/** Maintains the index of cached content. */
internal class CachedContentIndex @JvmOverloads constructor(
    databaseProvider: DatabaseProvider?,
    legacyStorageDir: File? = null,
    legacyStorageSecretKey: ByteArray? = null,
    legacyStorageEncrypt: Boolean = false,
    preferLegacyStorage: Boolean = false
) {

  private val keyToContent: HashMap<String, CachedContent> = HashMap()
  private val idToKey: SparseArray<String?> = SparseArray()
  private val removedIds: SparseBooleanArray = SparseBooleanArray()
  private val newIds: SparseBooleanArray = SparseBooleanArray()

  private var storage: Storage
  private var previousStorage: Storage? = null

  init {
    checkState(databaseProvider != null || legacyStorageDir != null)
    val databaseStorage: Storage? =
        if (databaseProvider != null) DatabaseStorage(databaseProvider) else null
    val legacyStorage: Storage? =
        if (legacyStorageDir != null)
          LegacyStorage(
              File(legacyStorageDir, FILE_NAME_ATOMIC),
              legacyStorageSecretKey,
              legacyStorageEncrypt)
        else null
    if (databaseStorage == null || (legacyStorage != null && preferLegacyStorage)) {
      storage = castNonNull(legacyStorage)!!
      previousStorage = databaseStorage
    } else {
      storage = databaseStorage
      previousStorage = legacyStorage
    }
  }

  constructor(databaseProvider: DatabaseProvider) : this(
      databaseProvider,
      /* legacyStorageDir= */ null,
      /* legacyStorageSecretKey= */ null,
      /* legacyStorageEncrypt= */ false,
      /* preferLegacyStorage= */ false
  )

  @WorkerThread
  @Throws(IOException::class)
  fun initialize(uid: Long) {
    storage.initialize(uid)
    previousStorage?.initialize(uid)
    val prev = previousStorage
    if (!storage.exists() && prev != null && prev.exists()) {
      prev.load(keyToContent, idToKey)
      storage.storeFully(keyToContent)
    } else {
      storage.load(keyToContent, idToKey)
    }
    if (prev != null) {
      prev.delete()
      previousStorage = null
    }
  }

  @WorkerThread
  @Throws(IOException::class)
  fun store() {
    storage.storeIncremental(keyToContent)
    val removedIdCount = removedIds.size()
    for (i in 0 until removedIdCount) {
      idToKey.remove(removedIds.keyAt(i))
    }
    removedIds.clear()
    newIds.clear()
  }

  fun getOrAdd(key: String): CachedContent {
    val cachedContent = keyToContent[key]
    return cachedContent ?: addNew(key)
  }

  operator fun get(key: String): CachedContent? {
    return keyToContent[key]
  }

  fun getAll(): Collection<CachedContent> {
    return Collections.unmodifiableCollection(keyToContent.values)
  }

  fun assignIdForKey(key: String): Int {
    return getOrAdd(key).id
  }

  fun getKeyForId(id: Int): String? {
    return idToKey.get(id)
  }

  fun maybeRemove(key: String) {
    val cachedContent = keyToContent[key]
    if (cachedContent != null && cachedContent.isEmpty && cachedContent.isFullyUnlocked) {
      keyToContent.remove(key)
      val id = cachedContent.id
      val neverStored = newIds.get(id)
      storage.onRemove(cachedContent, neverStored)
      if (neverStored) {
        idToKey.remove(id)
        newIds.delete(id)
      } else {
        idToKey.put(id, null)
        removedIds.put(id, true)
      }
    }
  }

  fun removeEmpty() {
    for (key in ImmutableSet.copyOf(keyToContent.keys)) {
      maybeRemove(key)
    }
  }

  fun getKeys(): Set<String> {
    return keyToContent.keys
  }

  fun applyContentMetadataMutations(key: String, mutations: ContentMetadataMutations) {
    val cachedContent = getOrAdd(key)
    if (cachedContent.applyMetadataMutations(mutations)) {
      storage.onUpdate(cachedContent)
    }
  }

  fun getContentMetadata(key: String): ContentMetadata {
    val cachedContent = get(key)
    return cachedContent?.metadata ?: DefaultContentMetadata.EMPTY
  }

  private fun addNew(key: String): CachedContent {
    val id = getNewId(idToKey)
    val cachedContent = CachedContent(id, key)
    keyToContent[key] = cachedContent
    idToKey.put(id, key)
    newIds.put(id, true)
    storage.onUpdate(cachedContent)
    return cachedContent
  }

  private interface Storage {
    fun initialize(uid: Long)
    @Throws(IOException::class)
    fun exists(): Boolean
    @Throws(IOException::class)
    fun delete()
    @Throws(IOException::class)
    fun load(content: HashMap<String, CachedContent>, idToKey: SparseArray<String?>)
    @Throws(IOException::class)
    fun storeFully(content: HashMap<String, CachedContent>)
    @Throws(IOException::class)
    fun storeIncremental(content: HashMap<String, CachedContent>)
    fun onUpdate(cachedContent: CachedContent)
    fun onRemove(cachedContent: CachedContent, neverStored: Boolean)
  }

  private class LegacyStorage(
      file: File,
      secretKey: ByteArray?,
      encrypt: Boolean
  ) : Storage {

    private val encrypt: Boolean
    private val cipher: Cipher?
    private val secretKeySpec: SecretKeySpec?
    private val random: SecureRandom?
    private val atomicFile: AtomicFile = AtomicFile(file)
    private var changed: Boolean = false
    private var bufferedOutputStream: ReusableBufferedOutputStream? = null

    init {
      checkState(secretKey != null || !encrypt)
      var c: Cipher? = null
      var keySpec: SecretKeySpec? = null
      if (secretKey != null) {
        Assertions.checkArgument(secretKey.size == 16)
        try {
          c = getCipher()
          keySpec = SecretKeySpec(secretKey, "AES")
        } catch (e: NoSuchAlgorithmException) {
          throw IllegalStateException(e)
        } catch (e: NoSuchPaddingException) {
          throw IllegalStateException(e)
        }
      } else {
        Assertions.checkArgument(!encrypt)
      }
      this.encrypt = encrypt
      this.cipher = c
      this.secretKeySpec = keySpec
      this.random = if (encrypt) SecureRandom() else null
    }

    override fun initialize(uid: Long) {}

    override fun exists(): Boolean {
      return atomicFile.exists()
    }

    override fun delete() {
      atomicFile.delete()
    }

    override fun load(
        content: HashMap<String, CachedContent>,
        idToKey: SparseArray<String?>
    ) {
      checkState(!changed)
      if (!readFile(content, idToKey)) {
        content.clear()
        idToKey.clear()
        atomicFile.delete()
      }
    }

    override fun storeFully(content: HashMap<String, CachedContent>) {
      writeFile(content)
      changed = false
    }

    override fun storeIncremental(content: HashMap<String, CachedContent>) {
      if (!changed) {
        return
      }
      storeFully(content)
    }

    override fun onUpdate(cachedContent: CachedContent) {
      changed = true
    }

    override fun onRemove(cachedContent: CachedContent, neverStored: Boolean) {
      changed = true
    }

    private fun readFile(
        content: HashMap<String, CachedContent>,
        idToKey: SparseArray<String?>
    ): Boolean {
      if (!atomicFile.exists()) {
        return true
      }

      var input: DataInputStream? = null
      try {
        val inputStream: InputStream = BufferedInputStream(atomicFile.openRead())
        input = DataInputStream(inputStream)
        val version = input.readInt()
        if (version < 0 || version > VERSION) {
          return false
        }

        val flags = input.readInt()
        if ((flags and FLAG_ENCRYPTED_INDEX) != 0) {
          if (cipher == null) {
            return false
          }
          val initializationVector = ByteArray(16)
          input.readFully(initializationVector)
          val ivParameterSpec = IvParameterSpec(initializationVector)
          try {
            cipher.init(Cipher.DECRYPT_MODE, castNonNull(secretKeySpec)!!, ivParameterSpec)
          } catch (e: InvalidKeyException) {
            throw IllegalStateException(e)
          } catch (e: InvalidAlgorithmParameterException) {
            throw IllegalStateException(e)
          }
          input = DataInputStream(CipherInputStream(inputStream, cipher))
        } else if (encrypt) {
          changed = true
        }

        val count = input.readInt()
        var hashCode = 0
        for (i in 0 until count) {
          val cachedContent = readCachedContent(version, input)
          content[cachedContent.key] = cachedContent
          idToKey.put(cachedContent.id, cachedContent.key)
          hashCode += hashCachedContent(cachedContent, version)
        }
        val fileHashCode = input.readInt()
        val isEOF = input.read() == -1
        if (fileHashCode != hashCode || !isEOF) {
          return false
        }
      } catch (e: IOException) {
        return false
      } finally {
        if (input != null) {
          Util.closeQuietly(input)
        }
      }
      return true
    }

    private fun writeFile(content: HashMap<String, CachedContent>) {
      var output: DataOutputStream? = null
      try {
        val outputStream: OutputStream = atomicFile.startWrite()
        if (bufferedOutputStream == null) {
          bufferedOutputStream = ReusableBufferedOutputStream(outputStream)
        } else {
          bufferedOutputStream!!.reset(outputStream)
        }
        val bufStream = bufferedOutputStream!!
        output = DataOutputStream(bufStream)
        output.writeInt(VERSION)

        val flags = if (encrypt) FLAG_ENCRYPTED_INDEX else 0
        output.writeInt(flags)

        if (encrypt) {
          val initializationVector = ByteArray(16)
          castNonNull(random)!!.nextBytes(initializationVector)
          output.write(initializationVector)
          val ivParameterSpec = IvParameterSpec(initializationVector)
          try {
            castNonNull(cipher)!!.init(Cipher.ENCRYPT_MODE, castNonNull(secretKeySpec)!!, ivParameterSpec)
          } catch (e: InvalidKeyException) {
            throw IllegalStateException(e)
          } catch (e: InvalidAlgorithmParameterException) {
            throw IllegalStateException(e)
          }
          output.flush()
          output = DataOutputStream(CipherOutputStream(bufStream, cipher))
        }

        output.writeInt(content.size)
        var hashCode = 0
        for (cachedContent in content.values) {
          writeCachedContent(cachedContent, output)
          hashCode += hashCachedContent(cachedContent, VERSION)
        }
        output.writeInt(hashCode)
        atomicFile.endWrite(output)
        output = null
      } finally {
        Util.closeQuietly(output)
      }
    }

    private fun hashCachedContent(cachedContent: CachedContent, version: Int): Int {
      var result = cachedContent.id
      result = 31 * result + cachedContent.key.hashCode()
      if (version < VERSION_METADATA_INTRODUCED) {
        val length = ContentMetadata.getContentLength(cachedContent.metadata)
        result = 31 * result + (length xor (length ushr 32)).toInt()
      } else {
        result = 31 * result + cachedContent.metadata.hashCode()
      }
      return result
    }

    private fun readCachedContent(version: Int, input: DataInputStream): CachedContent {
      val id = input.readInt()
      val key = input.readUTF()
      val metadata: DefaultContentMetadata =
          if (version < VERSION_METADATA_INTRODUCED) {
            val length = input.readLong()
            val mutations = ContentMetadataMutations()
            ContentMetadataMutations.setContentLength(mutations, length)
            DefaultContentMetadata.EMPTY.copyWithMutationsApplied(mutations)
          } else {
            readContentMetadata(input)
          }
      return CachedContent(id, key, metadata)
    }

    private fun writeCachedContent(cachedContent: CachedContent, output: DataOutputStream) {
      output.writeInt(cachedContent.id)
      output.writeUTF(cachedContent.key)
      writeContentMetadata(cachedContent.metadata, output)
    }

    companion object {
      private const val VERSION = 2
      private const val VERSION_METADATA_INTRODUCED = 2
      private const val FLAG_ENCRYPTED_INDEX = 1
    }
  }

  private class DatabaseStorage(private val databaseProvider: DatabaseProvider) : Storage {

    private var hexUid: String? = null
    private var tableName: String? = null

    override fun initialize(uid: Long) {
      val hex = java.lang.Long.toHexString(uid)
      hexUid = hex
      tableName = getTableName(hex)
    }

    @Throws(DatabaseIOException::class)
    override fun exists(): Boolean {
      return VersionTable.getVersion(
          databaseProvider.getReadableDatabase()!!,
          VersionTable.FEATURE_CACHE_CONTENT_METADATA,
          checkNotNull(hexUid)!!
      ) != VersionTable.VERSION_UNSET
    }

    @Throws(DatabaseIOException::class)
    override fun delete() {
      delete(databaseProvider, checkNotNull(hexUid)!!)
    }

    @Throws(IOException::class)
    override fun load(
        content: HashMap<String, CachedContent>,
        idToKey: SparseArray<String?>
    ) {
      checkState(pendingUpdates.size() == 0)
      try {
        val version =
            VersionTable.getVersion(
                databaseProvider.getReadableDatabase()!!,
                VersionTable.FEATURE_CACHE_CONTENT_METADATA,
                checkNotNull(hexUid)!!)
        if (version != TABLE_VERSION) {
          val writableDatabase = databaseProvider.getWritableDatabase()!!
          writableDatabase.beginTransactionNonExclusive()
          try {
            initializeTable(writableDatabase)
            writableDatabase.setTransactionSuccessful()
          } finally {
            writableDatabase.endTransaction()
          }
        }

        getCursor().use { cursor ->
          while (cursor.moveToNext()) {
            val id = cursor.getInt(COLUMN_INDEX_ID)
            val key = checkNotNull(cursor.getString(COLUMN_INDEX_KEY))!!
            val metadataBytes = cursor.getBlob(COLUMN_INDEX_METADATA)

            val inputStream = ByteArrayInputStream(metadataBytes)
            val input = DataInputStream(inputStream)
            val metadata = readContentMetadata(input)

            val cachedContent = CachedContent(id, key, metadata)
            content[cachedContent.key] = cachedContent
            idToKey.put(cachedContent.id, cachedContent.key)
          }
        }
      } catch (e: SQLiteException) {
        content.clear()
        idToKey.clear()
        throw DatabaseIOException(e)
      }
    }

    @Throws(IOException::class)
    override fun storeFully(content: HashMap<String, CachedContent>) {
      try {
        val writableDatabase = databaseProvider.getWritableDatabase()!!
        writableDatabase.beginTransactionNonExclusive()
        try {
          initializeTable(writableDatabase)
          for (cachedContent in content.values) {
            addOrUpdateRow(writableDatabase, cachedContent)
          }
          writableDatabase.setTransactionSuccessful()
          pendingUpdates.clear()
        } finally {
          writableDatabase.endTransaction()
        }
      } catch (e: SQLException) {
        throw DatabaseIOException(e)
      }
    }

    @Throws(IOException::class)
    override fun storeIncremental(content: HashMap<String, CachedContent>) {
      if (pendingUpdates.size() == 0) {
        return
      }
      try {
        val writableDatabase = databaseProvider.getWritableDatabase()!!
        writableDatabase.beginTransactionNonExclusive()
        try {
          for (i in 0 until pendingUpdates.size()) {
            val cachedContent = pendingUpdates.valueAt(i)
            if (cachedContent == null) {
              deleteRow(writableDatabase, pendingUpdates.keyAt(i))
            } else {
              addOrUpdateRow(writableDatabase, cachedContent)
            }
          }
          writableDatabase.setTransactionSuccessful()
          pendingUpdates.clear()
        } finally {
          writableDatabase.endTransaction()
        }
      } catch (e: SQLException) {
        throw DatabaseIOException(e)
      }
    }

    override fun onUpdate(cachedContent: CachedContent) {
      pendingUpdates.put(cachedContent.id, cachedContent)
    }

    override fun onRemove(cachedContent: CachedContent, neverStored: Boolean) {
      if (neverStored) {
        pendingUpdates.delete(cachedContent.id)
      } else {
        pendingUpdates.put(cachedContent.id, null)
      }
    }

    private fun getCursor(): Cursor {
      return databaseProvider
          .getReadableDatabase()!!
          .query(
              checkNotNull(tableName),
              COLUMNS,
              /* selection= */ null,
              /* selectionArgs= */ null,
              /* groupBy= */ null,
              /* having= */ null,
              /* orderBy= */ null)
    }

    @Throws(DatabaseIOException::class)
    private fun initializeTable(writableDatabase: SQLiteDatabase) {
      VersionTable.setVersion(
          writableDatabase,
          VersionTable.FEATURE_CACHE_CONTENT_METADATA,
          checkNotNull(hexUid)!!,
          TABLE_VERSION)
      dropTable(writableDatabase, checkNotNull(tableName)!!)
      writableDatabase.execSQL("CREATE TABLE $tableName $TABLE_SCHEMA")
    }

    private fun deleteRow(writableDatabase: SQLiteDatabase, key: Int) {
      writableDatabase.delete(
          checkNotNull(tableName), WHERE_ID_EQUALS, arrayOf(key.toString()))
    }

    @Throws(IOException::class)
    private fun addOrUpdateRow(writableDatabase: SQLiteDatabase, cachedContent: CachedContent) {
      val outputStream = ByteArrayOutputStream()
      writeContentMetadata(cachedContent.metadata, DataOutputStream(outputStream))
      val data = outputStream.toByteArray()

      val values = ContentValues()
      values.put(COLUMN_ID, cachedContent.id)
      values.put(COLUMN_KEY, cachedContent.key)
      values.put(COLUMN_METADATA, data)
      writableDatabase.replaceOrThrow(checkNotNull(tableName), /* nullColumnHack= */ null, values)
    }

    private val pendingUpdates = SparseArray<CachedContent?>()

    companion object {
      private const val TABLE_PREFIX = DatabaseProvider.TABLE_PREFIX + "CacheIndex"
      private const val TABLE_VERSION = 1

      private const val COLUMN_ID = "id"
      private const val COLUMN_KEY = "key"
      private const val COLUMN_METADATA = "metadata"

      private const val COLUMN_INDEX_ID = 0
      private const val COLUMN_INDEX_KEY = 1
      private const val COLUMN_INDEX_METADATA = 2

      private const val WHERE_ID_EQUALS = "$COLUMN_ID = ?"

      private val COLUMNS = arrayOf(COLUMN_ID, COLUMN_KEY, COLUMN_METADATA)
      private const val TABLE_SCHEMA =
          "($COLUMN_ID INTEGER PRIMARY KEY NOT NULL,$COLUMN_KEY TEXT NOT NULL,$COLUMN_METADATA BLOB NOT NULL)"

      @Throws(DatabaseIOException::class)
      fun delete(databaseProvider: DatabaseProvider, uid: Long) {
        delete(databaseProvider, java.lang.Long.toHexString(uid))
      }

      @Throws(DatabaseIOException::class)
      private fun delete(databaseProvider: DatabaseProvider, hexUid: String) {
        try {
          val tableName = getTableName(hexUid)
          val writableDatabase = databaseProvider.getWritableDatabase()!!
          writableDatabase.beginTransactionNonExclusive()
          try {
            VersionTable.removeVersion(
                writableDatabase, VersionTable.FEATURE_CACHE_CONTENT_METADATA, hexUid)
            dropTable(writableDatabase, tableName)
            writableDatabase.setTransactionSuccessful()
          } finally {
            writableDatabase.endTransaction()
          }
        } catch (e: SQLException) {
          throw DatabaseIOException(e)
        }
      }

      private fun dropTable(writableDatabase: SQLiteDatabase, tableName: String) {
        writableDatabase.execSQL("DROP TABLE IF EXISTS $tableName")
      }

      private fun getTableName(hexUid: String): String {
        return TABLE_PREFIX + hexUid
      }
    }
  }

  companion object {
    const val FILE_NAME_ATOMIC = "cached_content_index.exi"
    private const val INCREMENTAL_METADATA_READ_LENGTH = 10 * 1024 * 1024

    @JvmStatic
    fun isIndexFile(fileName: String): Boolean {
      return fileName.startsWith(FILE_NAME_ATOMIC)
    }

    @WorkerThread
    @JvmStatic
    @Throws(DatabaseIOException::class)
    fun delete(databaseProvider: DatabaseProvider, uid: Long) {
      DatabaseStorage.delete(databaseProvider, uid)
    }

    @SuppressLint("GetInstance")
    @Throws(NoSuchPaddingException::class, NoSuchAlgorithmException::class)
    private fun getCipher(): Cipher {
      if (Util.SDK_INT == 18) {
        try {
          return Cipher.getInstance("AES/CBC/PKCS5PADDING", "BC")
        } catch (ignored: Throwable) {
        }
      }
      return Cipher.getInstance("AES/CBC/PKCS5PADDING")
    }

    @VisibleForTesting
    @JvmStatic
    fun getNewId(idToKey: SparseArray<String?>): Int {
      val size = idToKey.size()
      var id = if (size == 0) 0 else idToKey.keyAt(size - 1) + 1
      if (id < 0) {
        id = 0
        while (id < size) {
          if (id != idToKey.keyAt(id)) {
            break
          }
          id++
        }
      }
      return id
    }

    @Throws(IOException::class)
    private fun readContentMetadata(input: DataInputStream): DefaultContentMetadata {
      val size = input.readInt()
      val metadata = HashMap<String, ByteArray>()
      for (i in 0 until size) {
        val name = input.readUTF()
        val valueSize = input.readInt()
        if (valueSize < 0) {
          throw IOException("Invalid value size: $valueSize")
        }
        var bytesRead = 0
        var nextBytesToRead = min(valueSize, INCREMENTAL_METADATA_READ_LENGTH)
        var value = Util.EMPTY_BYTE_ARRAY
        while (bytesRead != valueSize) {
          value = Arrays.copyOf(value, bytesRead + nextBytesToRead)
          input.readFully(value, bytesRead, nextBytesToRead)
          bytesRead += nextBytesToRead
          nextBytesToRead = min(valueSize - bytesRead, INCREMENTAL_METADATA_READ_LENGTH)
        }
        metadata[name] = value
      }
      return DefaultContentMetadata(metadata)
    }

    @Throws(IOException::class)
    private fun writeContentMetadata(
        metadata: DefaultContentMetadata,
        output: DataOutputStream
    ) {
      val entrySet = metadata.entrySet()
      output.writeInt(entrySet.size)
      for (entry in entrySet) {
        output.writeUTF(entry.key)
        val value = entry.value
        output.writeInt(value.size)
        output.write(value)
      }
    }
  }
}
