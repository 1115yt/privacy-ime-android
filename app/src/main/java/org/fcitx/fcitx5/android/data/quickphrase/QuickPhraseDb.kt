/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.quickphrase

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class QuickPhraseDb(context: Context) : SQLiteOpenHelper(
    context.applicationContext ?: context,
    DB_NAME,
    null,
    DB_VERSION
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_NAME (
                id TEXT PRIMARY KEY,
                grp TEXT NOT NULL,
                code TEXT NOT NULL,
                phrase TEXT NOT NULL,
                updated_ms INTEGER NOT NULL,
                deleted INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_qp_grp_del ON $TABLE_NAME (grp, deleted)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_qp_code ON $TABLE_NAME (code)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    fun listAll(includeDeleted: Boolean = true): List<QuickPhraseRecord> {
        val db = readableDatabase
        val selection = if (includeDeleted) null else "deleted=0"
        val out = mutableListOf<QuickPhraseRecord>()
        db.query(
            TABLE_NAME,
            arrayOf("id", "grp", "code", "phrase", "updated_ms", "deleted"),
            selection,
            null,
            null,
            null,
            "grp ASC, code ASC, updated_ms DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.add(
                    QuickPhraseRecord(
                        id = cursor.getString(0),
                        group = cursor.getString(1),
                        code = cursor.getString(2),
                        phrase = cursor.getString(3),
                        updatedMs = cursor.getLong(4),
                        deleted = cursor.getInt(5) != 0
                    )
                )
            }
        }
        return out
    }

    fun replaceAll(records: List<QuickPhraseRecord>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (r in records) {
                val cv = ContentValues().apply {
                    put("id", r.id)
                    put("grp", r.group)
                    put("code", r.code)
                    put("phrase", r.phrase)
                    put("updated_ms", r.updatedMs)
                    put("deleted", if (r.deleted) 1 else 0)
                }
                db.insertWithOnConflict(TABLE_NAME, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun upsert(record: QuickPhraseRecord) {
        val cv = ContentValues().apply {
            put("id", record.id)
            put("grp", record.group)
            put("code", record.code)
            put("phrase", record.phrase)
            put("updated_ms", record.updatedMs)
            put("deleted", if (record.deleted) 1 else 0)
        }
        writableDatabase.insertWithOnConflict(TABLE_NAME, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    companion object {
        private const val DB_NAME = "quickphrase_sync.db"
        private const val DB_VERSION = 1
        private const val TABLE_NAME = "quick_phrases"
    }
}
