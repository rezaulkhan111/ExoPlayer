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

import android.content.Context
import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.android.exoplayer2.util.Log

/**
 * An [SQLiteOpenHelper] that provides instances of a standalone database.
 *
 * <p>Suitable for use by applications that do not already have their own database, or that would
 * prefer to keep tables used by media library components isolated in their own database. Other
 * applications should prefer to use [DefaultDatabaseProvider] with their own [SQLiteOpenHelper].
 */
open class StandaloneDatabaseProvider(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, /* factory= */ null, VERSION),
    DatabaseProvider {

  override fun onCreate(db: SQLiteDatabase) {
    // Features create their own tables.
  }

  override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
    // Features handle their own upgrades.
  }

  override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
    wipeDatabase(db)
  }

  companion object {
    /** The file name used for the standalone database. */
    const val DATABASE_NAME = "exoplayer_internal.db"

    private const val VERSION = 1
    private const val TAG = "SADatabaseProvider"

    /**
     * Makes a best effort to wipe the existing database. The wipe may be incomplete if the database
     * contains foreign key constraints.
     */
    private fun wipeDatabase(db: SQLiteDatabase) {
      val columns = arrayOf("type", "name")
      db.query(
          "sqlite_master",
          columns,
          /* selection= */ null,
          /* selectionArgs= */ null,
          /* groupBy= */ null,
          /* having= */ null,
          /* orderBy= */ null
      ).use { cursor ->
        while (cursor.moveToNext()) {
          val type = cursor.getString(0)
          val name = cursor.getString(1)
          if ("sqlite_sequence" != name) {
            val sql = "DROP $type IF EXISTS $name"
            try {
              db.execSQL(sql)
            } catch (e: SQLException) {
              Log.e(TAG, "Error executing $sql", e)
            }
          }
        }
      }
    }
  }
}
