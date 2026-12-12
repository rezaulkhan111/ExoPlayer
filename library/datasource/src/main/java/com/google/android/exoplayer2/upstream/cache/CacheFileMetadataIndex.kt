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
package com.google.android.exoplayer2.upstream.cache

import android.content.ContentValues
import android.database.Cursor
import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.annotation.WorkerThread
import com.google.android.exoplayer2.database.DatabaseIOException
import com.google.android.exoplayer2.database.DatabaseProvider
import com.google.android.exoplayer2.database.VersionTable
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import java.util.HashMap

/** Maintains an index of cache file metadata. */
internal class CacheFileMetadataIndex(private val databaseProvider: DatabaseProvider) {

  private var tableName: String? = null

  /**
   * Initializes the index for the given cache UID.
   *
   * <p>This method may be slow and shouldn't normally be called on the main thread.
   *
   * @param uid The cache UID.
   * @throws DatabaseIOException If an error occurs initializing the index.
   */
  @WorkerThread
  @Throws(DatabaseIOException::class)
  fun initialize(uid: Long) {
    try {
      val hexUid = java.lang.Long.toHexString(uid)
      val name = getTableName(hexUid)
      tableName = name
      val readableDatabase = databaseProvider.getReadableDatabase()!!
      val version =
          VersionTable.getVersion(
              readableDatabase, VersionTable.FEATURE_CACHE_FILE_METADATA, hexUid)
      if (version != TABLE_VERSION) {
        val writableDatabase = databaseProvider.getWritableDatabase()!!
        writableDatabase.beginTransactionNonExclusive()
        try {
          VersionTable.setVersion(
              writableDatabase, VersionTable.FEATURE_CACHE_FILE_METADATA, hexUid, TABLE_VERSION)
          dropTable(writableDatabase, name)
          writableDatabase.execSQL("CREATE TABLE $name $TABLE_SCHEMA")
          writableDatabase.setTransactionSuccessful()
        } finally {
          writableDatabase.endTransaction()
        }
      }
    } catch (e: SQLiteException) {
      throw DatabaseIOException(e)
    }
  }

  /**
   * Returns all file metadata keyed by file name. The returned map is mutable and may be modified
   * by the caller.
   *
   * <p>This method may be slow and shouldn't normally be called on the main thread.
   *
   * @return The file metadata keyed by file name.
   * @throws DatabaseIOException If an error occurs loading the metadata.
   */
  @WorkerThread
  @Throws(DatabaseIOException::class)
  fun getAll(): Map<String, CacheFileMetadata> {
    try {
      getCursor().use { cursor ->
        val fileMetadata = HashMap<String, CacheFileMetadata>(cursor.count)
        while (cursor.moveToNext()) {
          val name = checkNotNull(cursor.getString(COLUMN_INDEX_NAME))!!
          val length = cursor.getLong(COLUMN_INDEX_LENGTH)
          val lastTouchTimestamp = cursor.getLong(COLUMN_INDEX_LAST_TOUCH_TIMESTAMP)
          fileMetadata[name] = CacheFileMetadata(length, lastTouchTimestamp)
        }
        return fileMetadata
      }
    } catch (e: SQLException) {
      throw DatabaseIOException(e)
    }
  }

  /**
   * Sets metadata for a given file.
   *
   * <p>This method may be slow and shouldn't normally be called on the main thread.
   *
   * @param name The name of the file.
   * @param length The file length.
   * @param lastTouchTimestamp The file last touch timestamp.
   * @throws DatabaseIOException If an error occurs setting the metadata.
   */
  @WorkerThread
  @Throws(DatabaseIOException::class)
  fun set(name: String, length: Long, lastTouchTimestamp: Long) {
    Assertions.checkNotNull(tableName)
    try {
      val writableDatabase = databaseProvider.getWritableDatabase()!!
      val values = ContentValues()
      values.put(COLUMN_NAME, name)
      values.put(COLUMN_LENGTH, length)
      values.put(COLUMN_LAST_TOUCH_TIMESTAMP, lastTouchTimestamp)
      writableDatabase.replaceOrThrow(tableName, /* nullColumnHack= */ null, values)
    } catch (e: SQLException) {
      throw DatabaseIOException(e)
    }
  }

  /**
   * Removes metadata.
   *
   * <p>This method may be slow and shouldn't normally be called on the main thread.
   *
   * @param name The name of the file whose metadata is to be removed.
   * @throws DatabaseIOException If an error occurs removing the metadata.
   */
  @WorkerThread
  @Throws(DatabaseIOException::class)
  fun remove(name: String) {
    Assertions.checkNotNull(tableName)
    try {
      val writableDatabase = databaseProvider.getWritableDatabase()!!
      writableDatabase.delete(tableName, WHERE_NAME_EQUALS, arrayOf(name))
    } catch (e: SQLException) {
      throw DatabaseIOException(e)
    }
  }

  /**
   * Removes metadata.
   *
   * <p>This method may be slow and shouldn't normally be called on the main thread.
   *
   * @param names The names of the files whose metadata is to be removed.
   * @throws DatabaseIOException If an error occurs removing the metadata.
   */
  @WorkerThread
  @Throws(DatabaseIOException::class)
  fun removeAll(names: Set<String>) {
    Assertions.checkNotNull(tableName)
    try {
      val writableDatabase = databaseProvider.getWritableDatabase()!!
      writableDatabase.beginTransactionNonExclusive()
      try {
        for (name in names) {
          writableDatabase.delete(tableName, WHERE_NAME_EQUALS, arrayOf(name))
        }
        writableDatabase.setTransactionSuccessful()
      } finally {
        writableDatabase.endTransaction()
      }
    } catch (e: SQLException) {
      throw DatabaseIOException(e)
    }
  }

  private fun getCursor(): Cursor {
    Assertions.checkNotNull(tableName)
    return databaseProvider
        .getReadableDatabase()!!
        .query(
            tableName,
            COLUMNS,
            /* selection= */ null,
            /* selectionArgs= */ null,
            /* groupBy= */ null,
            /* having= */ null,
            /* orderBy= */ null)
  }

  companion object {
    private const val TABLE_PREFIX = DatabaseProvider.TABLE_PREFIX + "CacheFileMetadata"
    private const val TABLE_VERSION = 1

    private const val COLUMN_NAME = "name"
    private const val COLUMN_LENGTH = "length"
    private const val COLUMN_LAST_TOUCH_TIMESTAMP = "last_touch_timestamp"

    private const val COLUMN_INDEX_NAME = 0
    private const val COLUMN_INDEX_LENGTH = 1
    private const val COLUMN_INDEX_LAST_TOUCH_TIMESTAMP = 2

    private const val WHERE_NAME_EQUALS = "$COLUMN_NAME = ?"

    private val COLUMNS = arrayOf(COLUMN_NAME, COLUMN_LENGTH, COLUMN_LAST_TOUCH_TIMESTAMP)
    private const val TABLE_SCHEMA =
        "($COLUMN_NAME TEXT PRIMARY KEY NOT NULL,$COLUMN_LENGTH INTEGER NOT NULL,$COLUMN_LAST_TOUCH_TIMESTAMP INTEGER NOT NULL)"

    /**
     * Deletes index data for the specified cache.
     *
     * <p>This method may be slow and shouldn't normally be called on the main thread.
     *
     * @param databaseProvider Provides the database in which the index is stored.
     * @param uid The cache UID.
     * @throws DatabaseIOException If an error occurs deleting the index data.
     */
    @WorkerThread
    @JvmStatic
    @Throws(DatabaseIOException::class)
    fun delete(databaseProvider: DatabaseProvider, uid: Long) {
      val hexUid = java.lang.Long.toHexString(uid)
      try {
        val tableName = getTableName(hexUid)
        val writableDatabase = databaseProvider.getWritableDatabase()!!
        writableDatabase.beginTransactionNonExclusive()
        try {
          VersionTable.removeVersion(
              writableDatabase, VersionTable.FEATURE_CACHE_FILE_METADATA, hexUid)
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
