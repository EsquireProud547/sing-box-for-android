package io.nekohasekai.sfa.database

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [Profile::class, RemoteServer::class, OverrideItem::class],
    version = 5,
    exportSchema = true,
)
abstract class ProfileDatabase : RoomDatabase() {
    abstract fun profileDao(): Profile.Dao

    abstract fun remoteServerDao(): RemoteServer.Dao

    abstract fun overrideDao(): OverrideItem.Dao

    companion object {
        val MIGRATION_1_2 =
            object : Migration(1, 2) {
                override fun migrate(database: SupportSQLiteDatabase) {
                    // Add icon column to profiles table with default value null
                    database.execSQL("ALTER TABLE profiles ADD COLUMN icon TEXT DEFAULT NULL")
                }
            }

        val MIGRATION_2_3 =
            object : Migration(2, 3) {
                override fun migrate(database: SupportSQLiteDatabase) {
                    database.execSQL(
                        "CREATE TABLE IF NOT EXISTS `remote_servers` (" +
                            "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                            "`userOrder` INTEGER NOT NULL, " +
                            "`name` TEXT NOT NULL, " +
                            "`url` TEXT NOT NULL, " +
                            "`secret` TEXT NOT NULL)",
                    )
                }
            }

        val MIGRATION_3_4 =
            object : Migration(3, 4) {
                override fun migrate(database: SupportSQLiteDatabase) {
                    database.execSQL(
                        "CREATE TABLE IF NOT EXISTS `overrides` (" +
                            "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                            "`userOrder` INTEGER NOT NULL, " +
                            "`name` TEXT NOT NULL, " +
                            "`type` TEXT NOT NULL, " +
                            "`enabled` INTEGER NOT NULL, " +
                            "`scopeProfileId` INTEGER NOT NULL, " +
                            "`path` TEXT NOT NULL, " +
                            "`remoteUrl` TEXT NOT NULL, " +
                            "`autoUpdate` INTEGER NOT NULL, " +
                            "`lastUpdated` INTEGER NOT NULL, " +
                            "`scriptOptionsJson` TEXT NOT NULL)",
                    )
                }
            }

        val MIGRATION_4_5 =
            object : Migration(4, 5) {
                override fun migrate(database: SupportSQLiteDatabase) {
                    database.execSQL(
                        "ALTER TABLE `overrides` ADD COLUMN `updateViaProxy` INTEGER NOT NULL DEFAULT 0",
                    )
                }
            }
    }
}
