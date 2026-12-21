package com.multitts.assigner.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Dao
interface BookDao {
    @Query("SELECT * FROM books ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<BookProjectEntity>>

    @Query("SELECT * FROM books ORDER BY updatedAt DESC")
    suspend fun getAll(): List<BookProjectEntity>

    @Query("SELECT * FROM books WHERE id = :bookId")
    fun observeById(bookId: Long): Flow<BookProjectEntity?>

    @Query("SELECT * FROM books WHERE id = :bookId")
    suspend fun getById(bookId: Long): BookProjectEntity?

    @Query("SELECT * FROM books WHERE legadoBookUrl = :bookUrl LIMIT 1")
    suspend fun getByLegadoUrl(bookUrl: String): BookProjectEntity?

    @Insert
    suspend fun insert(book: BookProjectEntity): Long

    @Update
    suspend fun update(book: BookProjectEntity)

    @Query("DELETE FROM books WHERE id = :bookId")
    suspend fun deleteById(bookId: Long)
}

@Dao
interface RoleDao {
    @Query("SELECT * FROM roles WHERE bookId = :bookId ORDER BY isHidden ASC, dialogueCount DESC, totalCount DESC, name ASC")
    fun observeByBook(bookId: Long): Flow<List<CharacterRoleEntity>>

    @Query("SELECT * FROM roles WHERE bookId = :bookId")
    suspend fun getByBook(bookId: Long): List<CharacterRoleEntity>

    @Query("SELECT * FROM roles WHERE id = :roleId")
    suspend fun getById(roleId: Long): CharacterRoleEntity?

    @Query("SELECT * FROM roles WHERE bookId = :bookId AND name = :name LIMIT 1")
    suspend fun findByBookAndName(bookId: Long, name: String): CharacterRoleEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSingle(role: CharacterRoleEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(roles: List<CharacterRoleEntity>)

    @Update
    suspend fun update(role: CharacterRoleEntity)

    @Query("DELETE FROM roles WHERE id = :roleId")
    suspend fun deleteById(roleId: Long)

    @Query("DELETE FROM roles WHERE bookId = :bookId")
    suspend fun deleteByBook(bookId: Long)

    @Transaction
    suspend fun replaceBookRoles(bookId: Long, roles: List<CharacterRoleEntity>) {
        deleteByBook(bookId)
        insertAll(roles)
    }
}

@Dao
interface VoiceDao {
    @Query(
        "SELECT * FROM voices ORDER BY isPinned DESC, " +
            "CASE WHEN customOrder >= 0 THEN 0 ELSE 1 END ASC, " +
            "customOrder ASC, naturalnessScore DESC, id ASC"
    )
    fun observeAll(): Flow<List<VoiceProfileEntity>>

    @Query("SELECT * FROM voices")
    suspend fun getAll(): List<VoiceProfileEntity>

    @Query("SELECT COUNT(*) FROM voices")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(voices: List<VoiceProfileEntity>)

    @Query("UPDATE voices SET isPinned = :pinned, isBlacklisted = CASE WHEN :pinned THEN 0 ELSE isBlacklisted END WHERE id = :id")
    suspend fun setPinned(id: String, pinned: Boolean)

    @Query("UPDATE voices SET isBlacklisted = :blacklisted, isPinned = CASE WHEN :blacklisted THEN 0 ELSE isPinned END, isPendingReview = 0 WHERE id = :id")
    suspend fun setBlacklisted(id: String, blacklisted: Boolean)

    @Query("UPDATE voices SET isPendingReview = 0, isBlacklisted = 0 WHERE id = :id")
    suspend fun approveNewVoice(id: String)

    @Query("UPDATE voices SET isPendingReview = 0 WHERE isPendingReview = 1")
    suspend fun approveAllNewVoices()

    @Query("UPDATE voices SET pool = :pool, gender = :gender, isNarrator = :isNarrator, isUserRegrouped = 1, isPendingReview = 0 WHERE id = :id")
    suspend fun updateVoiceGrouping(id: String, pool: String, gender: String, isNarrator: Boolean)

    @Query("UPDATE voices SET speed = :speed, pitch = :pitch, volume = :volume WHERE id = :id")
    suspend fun updateVoiceAudioParams(id: String, speed: Float, pitch: Float, volume: Float)

    @Query("UPDATE voices SET speed = 1.0, pitch = 1.0, volume = 1.0")
    suspend fun resetAllVoiceAudioParams()

    @Query("UPDATE voices SET isMissingInMultiTts = :missing WHERE id = :id")
    suspend fun setMissingInMultiTts(id: String, missing: Boolean)

    @Query("DELETE FROM voices WHERE isMissingInMultiTts = 1")
    suspend fun deleteMissingVoices(): Int

    @Query("SELECT COUNT(*) FROM voices WHERE isMissingInMultiTts = 1")
    suspend fun countMissingVoices(): Int

    @Query("DELETE FROM voices WHERE id = :id")
    suspend fun deleteVoiceById(id: String): Int

    @Query("DELETE FROM voices WHERE id IN (:ids)")
    suspend fun deleteVoicesByIds(ids: List<String>): Int

    @Query("UPDATE voices SET isNarratorExcluded = :excluded WHERE id = :id")
    suspend fun setNarratorExcluded(id: String, excluded: Boolean)

    @Query("UPDATE voices SET customOrder = :order WHERE id = :id")
    suspend fun setCustomOrder(id: String, order: Int)

    @Query("UPDATE voices SET customOrder = -1 WHERE pool = :pool")
    suspend fun resetPoolOrder(pool: String)

    @Transaction
    suspend fun updatePoolOrders(orderedVoiceIds: List<String>) {
        orderedVoiceIds.forEachIndexed { idx, id ->
            setCustomOrder(id, idx)
        }
    }

    @Query("SELECT * FROM engines ORDER BY voiceCount DESC")
    fun observeEngines(): Flow<List<EngineStateEntity>>

    @Query("SELECT * FROM engines")
    suspend fun getEngines(): List<EngineStateEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEngines(engines: List<EngineStateEntity>)

    @Query("UPDATE engines SET isEnabled = :enabled WHERE engineCode = :code")
    suspend fun setEngineEnabled(code: String, enabled: Boolean)

    @Query("DELETE FROM voices WHERE engineCode = :engineCode AND isCustomImported = 1")
    suspend fun deleteCustomVoicesByEngine(engineCode: String): Int

    @Query("UPDATE voices SET tier = :tier, isPendingReview = 0 WHERE id = :id")
    suspend fun setVoiceTier(id: String, tier: String)

    @Query("DELETE FROM voices")
    suspend fun deleteAllVoices(): Int

    @Query("DELETE FROM engines WHERE engineCode = :engineCode")
    suspend fun deleteEngine(engineCode: String)

    @Query("DELETE FROM engines")
    suspend fun deleteAllEngines()
}

@Dao
interface BlacklistDao {
    @Query("SELECT word FROM blacklist_words ORDER BY word ASC")
    fun observeAll(): Flow<List<String>>

    @Query("SELECT word FROM blacklist_words")
    suspend fun getAll(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: BlacklistWordEntity)

    @Query("DELETE FROM blacklist_words WHERE word = :word")
    suspend fun delete(word: String)
}

@Dao
interface CorrectionDao {
    @Query("SELECT * FROM correction_samples ORDER BY createdAtMs DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 500): List<CorrectionSampleEntity>

    @Query("SELECT COUNT(*) FROM correction_samples")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: CorrectionSampleEntity): Long

    @Query("DELETE FROM correction_samples WHERE bookKey = :bookKey")
    suspend fun deleteByBook(bookKey: String)

    @Query("DELETE FROM correction_samples")
    suspend fun deleteAll()
}

@Database(
    entities = [
        BookProjectEntity::class,
        CharacterRoleEntity::class,
        VoiceProfileEntity::class,
        EngineStateEntity::class,
        BlacklistWordEntity::class,
        CorrectionSampleEntity::class
    ],
    version = 10,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun bookDao(): BookDao
    abstract fun roleDao(): RoleDao
    abstract fun voiceDao(): VoiceDao
    abstract fun blacklistDao(): BlacklistDao
    abstract fun correctionDao(): CorrectionDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE voices ADD COLUMN customOrder INTEGER NOT NULL DEFAULT -1")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE roles ADD COLUMN firstPos INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE roles ADD COLUMN lastPos INTEGER NOT NULL DEFAULT -1")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE books ADD COLUMN legadoBookUrl TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE books ADD COLUMN legadoLastChapterIndex INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE books ADD COLUMN legadoScannedChapters INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE roles ADD COLUMN isDynamic INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS blacklist_words (" +
                        "word TEXT NOT NULL, " +
                        "PRIMARY KEY(word))"
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE voices ADD COLUMN isPendingReview INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE voices ADD COLUMN isUserRegrouped INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE voices ADD COLUMN sourceRelativePath TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE voices ADD COLUMN discoveredAtMs INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE books ADD COLUMN sourceUri TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE voices ADD COLUMN speed REAL NOT NULL DEFAULT 1.0")
                db.execSQL("ALTER TABLE voices ADD COLUMN pitch REAL NOT NULL DEFAULT 1.0")
                db.execSQL("ALTER TABLE voices ADD COLUMN volume REAL NOT NULL DEFAULT 1.0")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS correction_samples (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "bookKey TEXT NOT NULL, " +
                        "utteranceText TEXT NOT NULL, " +
                        "contextSnippet TEXT NOT NULL DEFAULT '', " +
                        "segmentType TEXT NOT NULL DEFAULT 'DIALOGUE', " +
                        "predictedSpeaker TEXT NOT NULL DEFAULT '', " +
                        "correctedSpeaker TEXT NOT NULL, " +
                        "prevSpeaker TEXT NOT NULL DEFAULT '', " +
                        "keywordsCsv TEXT NOT NULL DEFAULT '', " +
                        "createdAtMs INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_correction_samples_bookKey ON correction_samples(bookKey)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_correction_samples_createdAtMs ON correction_samples(createdAtMs)")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE voices ADD COLUMN isMissingInMultiTts INTEGER NOT NULL DEFAULT 0")
            }
        }
    }
}
