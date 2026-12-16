/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.db

import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [ClipboardEntry::class],
    version = 5,
    autoMigrations = [
        AutoMigration(from = 1, to = 2),
        AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4)
    ]
)
abstract class ClipboardDatabase : RoomDatabase() {
    abstract fun clipboardDao(): ClipboardDao

    companion object {
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `${ClipboardEntry.TABLE_NAME}` ADD COLUMN `contentHash` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `${ClipboardEntry.TABLE_NAME}` ADD COLUMN `imagePath` TEXT")
                db.execSQL("ALTER TABLE `${ClipboardEntry.TABLE_NAME}` ADD COLUMN `thumbPath` TEXT")
                db.execSQL("ALTER TABLE `${ClipboardEntry.TABLE_NAME}` ADD COLUMN `width` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `${ClipboardEntry.TABLE_NAME}` ADD COLUMN `height` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `${ClipboardEntry.TABLE_NAME}` ADD COLUMN `status` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `${ClipboardEntry.TABLE_NAME}` ADD COLUMN `expiryAt` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_clipboard_contentHash` ON `${ClipboardEntry.TABLE_NAME}` (`contentHash`)")
            }
        }
    }
}
