package io.github.codebywoochan.signalkit.storage

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * The event database, stored in the app's private `databases/` directory.
 *
 * Schema changes: bump [version], add a Migration to [MIGRATIONS] with a migration test, and
 * commit the exported schema under `storage/schemas/`. Never use
 * `fallbackToDestructiveMigration`; stored events cannot be recovered once dropped.
 */
@Database(
    entities = [
        EventEntity::class,
        RuleEntity::class,
        RuleVersionEntity::class,
        EventRuleMatchEntity::class,
        EventFieldEntity::class,
        CheckpointEntity::class,
        CollectionLogEntity::class,
    ],
    version = 2,
    exportSchema = true,
)
internal abstract class SignalDatabase : RoomDatabase() {
    abstract fun events(): EventDao
    abstract fun rules(): RuleDao
    abstract fun logs(): LogDao
    abstract fun checkpoints(): CheckpointDao

    companion object {
        const val NAME = StoreConfig.DEFAULT_DATABASE_NAME

        /** Adds stored_at, previous-event and duplicate-suspect columns and the rule_versions table. Keeps all existing data. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE events ADD COLUMN stored_at INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE events ADD COLUMN previous_event_row_id INTEGER")
                db.execSQL("ALTER TABLE events ADD COLUMN duplicate_suspect_of INTEGER")
                db.execSQL("UPDATE events SET stored_at = received_at")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_events_content_hash ON events (content_hash)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_events_stored_at ON events (stored_at)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS rule_versions (rule_id INTEGER NOT NULL, version INTEGER NOT NULL, " +
                        "name TEXT NOT NULL, storage_policy TEXT NOT NULL, definition_json TEXT NOT NULL, " +
                        "format_version INTEGER NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(rule_id, version))",
                )
                // Seed history with the current definitions. Schema 1 kept no older versions, so those can't be restored.
                db.execSQL(
                    "INSERT OR IGNORE INTO rule_versions (rule_id, version, name, storage_policy, definition_json, format_version, created_at) " +
                        "SELECT id, version, name, storage_policy, definition_json, format_version, updated_at FROM collection_rules",
                )
            }
        }

        val MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_1_2)

        fun create(context: Context, config: StoreConfig = StoreConfig()): SignalDatabase =
            (if (config.inMemory) Room.inMemoryDatabaseBuilder(context.applicationContext, SignalDatabase::class.java)
            else Room.databaseBuilder(context.applicationContext, SignalDatabase::class.java, config.databaseName))
                .addMigrations(*MIGRATIONS)
                .build()
    }
}
