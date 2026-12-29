package com.socialgrab.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.TypeConverters

@Database(entities = [ContentEntity::class, CategoryEntity::class], version = 5, exportSchema = false)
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

        /**
         * v1.1.32: migrazione 2 -> 3 NON distruttiva (colonne method e
         * failedMethods nei contents, per la richiesta di Ale: vedere con
         * quale metodo e' stato scaricato un post e quali sono falliti).
         * La cronologia esistente non si tocca.
         */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `contents` ADD COLUMN `method` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `contents` ADD COLUMN `failedMethods` TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * v1.1.73: migrazione 3 -> 4 NON distruttiva (colonna failedItems
         * nei contents, per il resoconto dei falliti del profilo intero).
         * La cronologia esistente non si tocca.
         */
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `contents` ADD COLUMN `failedItems` TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * v1.1.74: migrazione 4 -> 5 NON distruttiva (colonna accountUsed
         * nei contents, per la richiesta di Ale: vedere nel dettaglio del
         * post se il download ha usato il SUO account o e' stato anonimo).
         * La cronologia esistente non si tocca.
         */
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `contents` ADD COLUMN `accountUsed` INTEGER NOT NULL DEFAULT 0")
            }
        }

        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "socialgrab.db"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5).fallbackToDestructiveMigration()
                    .build().also { instance = it }
            }
    }
}
