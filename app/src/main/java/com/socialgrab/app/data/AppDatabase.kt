package com.socialgrab.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.TypeConverters

@Database(entities = [ContentEntity::class, CategoryEntity::class], version = 2, exportSchema = false)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun contentDao(): ContentDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        /**
         * v1.1.18: migrazione 1 -> 2 (tabella categories + colonna
         * categories nei contents) NON distruttiva: la cronologia di Ale
         * NON si tocca. Il fallback distruttivo resta solo come rete di
         * sicurezza per le versioni future.
         */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `categories` " +
                        "(`name` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`name`))"
                )
                db.execSQL("ALTER TABLE `contents` ADD COLUMN `categories` TEXT NOT NULL DEFAULT ''")
            }
        }

        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "socialgrab.db"
                ).addMigrations(MIGRATION_1_2).fallbackToDestructiveMigration()
                    .build().also { instance = it }
            }
    }
}
