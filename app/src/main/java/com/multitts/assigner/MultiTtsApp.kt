package com.multitts.assigner

import android.app.Application
import androidx.room.Room
import com.multitts.assigner.data.db.AppDatabase
import com.multitts.assigner.data.repo.AppRepository
import com.multitts.assigner.data.repo.SettingsStore

class MultiTtsApp : Application() {
    val database: AppDatabase by lazy {
        Room.databaseBuilder(
            applicationContext,
            AppDatabase::class.java,
            "multitts_assigner.db"
        )
            .addMigrations(
                AppDatabase.MIGRATION_1_2,
                AppDatabase.MIGRATION_2_3,
                AppDatabase.MIGRATION_3_4
            )
            .build()
    }

    val settingsStore: SettingsStore by lazy {
        SettingsStore(applicationContext)
    }

    val repository: AppRepository by lazy {
        AppRepository(applicationContext, database, settingsStore)
    }
}
