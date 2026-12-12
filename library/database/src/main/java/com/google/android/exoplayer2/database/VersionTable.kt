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
package com.google.android.exoplayer2.database

import android.content.ContentValues
import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import androidx.annotation.IntDef
import com.google.android.exoplayer2.ExoPlayerLibraryInfo
import com.google.android.exoplayer2.util.Util

/**
 * Utility methods for accessing versions of media library database components. This allows them to
 * be versioned independently to the version of the containing database.
 */
class VersionTable private constructor() {

  @MustBeDocumented
  @Retention(AnnotationRetention.SOURCE)
  @Target(
      AnnotationTarget.FIELD,
      AnnotationTarget.FUNCTION,
      AnnotationTarget.PROPERTY_GETTER,
      AnnotationTarget.PROPERTY_SETTER,
      AnnotationTarget.VALUE_PARAMETER,
      AnnotationTarget.LOCAL_VARIABLE,
      AnnotationTarget.TYPE
  )
  @IntDef(
      FEATURE_OFFLINE,
      FEATURE_CACHE_CONTENT_METADATA,
      FEATURE_CACHE_FILE_METADATA,
      FEATURE_EXTERNAL
  )
  private annotation class Feature

  companion object {

    init {
      ExoPlayerLibraryInfo.registerModule("goog.exo.database")
    }

    /** Returned by [getVersion] if the version is unset. */
    const val VERSION_UNSET = -1

    /** Version of tables used for offline functionality. */
    const val FEATURE_OFFLINE = 0

    /** Version of tables used for cache content metadata. */
    const val FEATURE_CACHE_CONTENT_METADATA = 1

    /** Version of tables used for cache file metadata. */
    const val FEATURE_CACHE_FILE_METADATA = 2

    /** Version of tables used from external features. */
    const val FEATURE_EXTERNAL = 1000

    private const val TABLE_NAME = DatabaseProvider.TABLE_PREFIX + "Versions"

    private const val COLUMN_FEATURE = "feature"
    private const val COLUMN_INSTANCE_UID = "instance_uid"
    private const val COLUMN_VERSION = "version"

    private const val WHERE_FEATURE_AND_INSTANCE_UID_EQUALS =
        "$COLUMN_FEATURE = ? AND $COLUMN_INSTANCE_UID = ?"

    private const val PRIMARY_KEY = "PRIMARY KEY ($COLUMN_FEATURE, $COLUMN_INSTANCE_UID)"
    private const val SQL_CREATE_TABLE_IF_NOT_EXISTS =
        "CREATE TABLE IF NOT EXISTS $TABLE_NAME ($COLUMN_FEATURE INTEGER NOT NULL,$COLUMN_INSTANCE_UID TEXT NOT NULL,$COLUMN_VERSION INTEGER NOT NULL,$PRIMARY_KEY)"

    /**
     * Sets the version of a specified instance of a specified feature.
     *
     * @param writableDatabase The database to update.
     * @param feature The feature.
     * @param instanceUid The unique identifier of the instance of the feature.
     * @param version The version.
     * @throws DatabaseIOException If an error occurs executing the SQL.
     */
    @JvmStatic
    @Throws(DatabaseIOException::class)
    fun setVersion(
        writableDatabase: SQLiteDatabase,
        @Feature feature: Int,
        instanceUid: String,
        version: Int
    ) {
      try {
        writableDatabase.execSQL(SQL_CREATE_TABLE_IF_NOT_EXISTS)
        val values = ContentValues()
        values.put(COLUMN_FEATURE, feature)
        values.put(COLUMN_INSTANCE_UID, instanceUid)
        values.put(COLUMN_VERSION, version)
        writableDatabase.replaceOrThrow(TABLE_NAME, /* nullColumnHack= */ null, values)
      } catch (e: SQLException) {
        throw DatabaseIOException(e)
      }
    }

    /**
     * Removes the version of a specified instance of a feature.
     *
     * @param writableDatabase The database to update.
     * @param feature The feature.
     * @param instanceUid The unique identifier of the instance of the feature.
     * @throws DatabaseIOException If an error occurs executing the SQL.
     */
    @JvmStatic
    @Throws(DatabaseIOException::class)
    fun removeVersion(
        writableDatabase: SQLiteDatabase,
        @Feature feature: Int,
        instanceUid: String
    ) {
      try {
        if (!Util.tableExists(writableDatabase, TABLE_NAME)) {
          return
        }
        writableDatabase.delete(
            TABLE_NAME,
            WHERE_FEATURE_AND_INSTANCE_UID_EQUALS,
            featureAndInstanceUidArguments(feature, instanceUid))
      } catch (e: SQLException) {
        throw DatabaseIOException(e)
      }
    }

    /**
     * Returns the version of a specified instance of a feature, or [VERSION_UNSET] if no
     * version is set.
     *
     * @param database The database to query.
     * @param feature The feature.
     * @param instanceUid The unique identifier of the instance of the feature.
     * @return The version, or [VERSION_UNSET] if no version is set.
     * @throws DatabaseIOException If an error occurs executing the SQL.
     */
    @JvmStatic
    @Throws(DatabaseIOException::class)
    fun getVersion(
        database: SQLiteDatabase,
        @Feature feature: Int,
        instanceUid: String
    ): Int {
      try {
        if (!Util.tableExists(database, TABLE_NAME)) {
          return VERSION_UNSET
        }
        database.query(
            TABLE_NAME,
            arrayOf(COLUMN_VERSION),
            WHERE_FEATURE_AND_INSTANCE_UID_EQUALS,
            featureAndInstanceUidArguments(feature, instanceUid),
            /* groupBy= */ null,
            /* having= */ null,
            /* orderBy= */ null
        ).use { cursor ->
          if (cursor.count == 0) {
            return VERSION_UNSET
          }
          cursor.moveToNext()
          return cursor.getInt(/* COLUMN_VERSION index */ 0)
        }
      } catch (e: SQLException) {
        throw DatabaseIOException(e)
      }
    }

    private fun featureAndInstanceUidArguments(feature: Int, instance: String): Array<String> {
      return arrayOf(feature.toString(), instance)
    }
  }
}
