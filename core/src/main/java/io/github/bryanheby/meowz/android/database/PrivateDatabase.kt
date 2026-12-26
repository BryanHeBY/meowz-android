package io.github.bryanheby.meowz.android.database

import androidx.annotation.VisibleForTesting
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.bryanheby.meowz.android.Core
import java.io.File

@Database(entities = [ClashProfile::class, DailyTraffic::class], version = 8)
abstract class PrivateDatabase : RoomDatabase() {
    companion object {
        // Every shipped schema step must have a migration here; the SQL
        // mirrors core/schemas/.../{N}.json. Without them Room falls back to
        // dropping every table, wiping all profiles and traffic history.
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `daily_traffic` (`date` TEXT NOT NULL, " +
                        "`tx` INTEGER NOT NULL, `rx` INTEGER NOT NULL, PRIMARY KEY(`date`))",
                )
            }
        }
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `clash_profile` ADD COLUMN `selected_proxy` TEXT NOT NULL DEFAULT ''")
            }
        }
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `clash_profile` ADD COLUMN `yaml_backup` TEXT NOT NULL DEFAULT ''")
                // Seed the revert target with the current config so "revert"
                // doesn't blank out a migrated profile.
                db.execSQL("UPDATE `clash_profile` SET `yaml_backup` = `yaml_content`")
            }
        }
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // subscription-userinfo plan usage. 0 is "not reported", the
                // same value a fetch without the header writes.
                db.execSQL("ALTER TABLE `clash_profile` ADD COLUMN `sub_upload` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `clash_profile` ADD COLUMN `sub_download` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `clash_profile` ADD COLUMN `sub_total` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `clash_profile` ADD COLUMN `sub_expire` INTEGER NOT NULL DEFAULT 0")
            }
        }
        // Existing subscriptions get auto-update ON at the default interval,
        // the same as a new one: a stale node list fails quietly, which is
        // what the feature exists to prevent, and hand-edited configs stay
        // safe because the worker skips them (AutoUpdateSchedule.isDue). The
        // DEFAULTs must match ClashProfile's @ColumnInfo, which Room validates.
        @VisibleForTesting
        internal val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `clash_profile` ADD COLUMN `auto_update` INTEGER NOT NULL DEFAULT 1")
                db.execSQL(
                    "ALTER TABLE `clash_profile` ADD COLUMN `update_interval_hours` INTEGER NOT NULL DEFAULT 24",
                )
            }
        }

        @VisibleForTesting
        internal val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE clash_profile ADD COLUMN applied_yaml TEXT NOT NULL DEFAULT ''")
            }
        }

        @VisibleForTesting
        internal val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE clash_profile ADD COLUMN revision INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE clash_profile ADD COLUMN activation TEXT NOT NULL DEFAULT 'Unknown'")
                db.execSQL("ALTER TABLE clash_profile ADD COLUMN applied_revision INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE clash_profile ADD COLUMN rejected_revision INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val instance by lazy {
            // Keep the original SQLite name on an unmigrated install. SQLite
            // opens its WAL together with the database even across a restart.
            val legacy = Core.deviceStorage.getDatabasePath("mihomo.db")
            val current = Core.deviceStorage.getDatabasePath("meow.db")
            Room.databaseBuilder(Core.deviceStorage, PrivateDatabase::class.java, profileDatabaseName(legacy, current))
                .enableMultiInstanceInvalidation()
                .allowMainThreadQueries()
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
                // Only reached when no migration path exists (e.g. a downgrade).
                .fallbackToDestructiveMigration()
                .build()
        }

        val profileDao get() = instance.profileDao()
        val dailyTrafficDao get() = instance.dailyTrafficDao()

        // Keep the selected row stable across the DNS file and resolver commit.
        internal fun <T> withProfileTransaction(block: () -> T): T =
            instance.runInTransaction(java.util.concurrent.Callable { block() })
    }

    abstract fun profileDao(): ProfileDao
    abstract fun dailyTrafficDao(): DailyTrafficDao
}

internal fun profileDatabaseName(legacy: File, current: File): String =
    if (current.exists() || !legacy.exists()) current.name else legacy.name
