package com.wantox86.kangfilex.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(entities = [ServerEntity::class, KnownHostEntity::class], version = 2, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun serverDao(): ServerDao
    abstract fun knownHostDao(): KnownHostDao

    companion object {
        /** v1 -> v2: tabel `known_hosts` (TOFU host key SFTP). Tabel `servers` tidak berubah. */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                for (sql in MIGRATION_1_2_SQL) db.execSQL(sql)
            }
        }

        internal val MIGRATION_1_2_SQL: List<String> = listOf(
            "CREATE TABLE IF NOT EXISTS `known_hosts` (`host` TEXT NOT NULL, `port` INTEGER NOT NULL, " +
                "`keyType` TEXT NOT NULL, `fingerprintSha256` TEXT NOT NULL, `trustedAt` INTEGER NOT NULL, " +
                "PRIMARY KEY(`host`, `port`, `keyType`))"
        )

        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                "kangfilex.db"
            ).addMigrations(MIGRATION_1_2).build()
    }
}
