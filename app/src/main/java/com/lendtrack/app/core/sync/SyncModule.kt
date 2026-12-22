package com.lendtrack.app.core.sync

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "lendtrack_sync_prefs")

@Module
@InstallIn(SingletonComponent::class)
object SyncModule {
    @Provides
    fun provideSyncTrigger(manager: FirebaseSyncManager, @ApplicationContext context: Context): SyncTrigger =
        SyncTrigger {
            manager.onLocalWrite()
            // Scheduling failure must not report an already committed payment as failed.
            try {
                com.lendtrack.app.workers.LedgerSyncWorker.afterWrite(context)
            } catch (e: IllegalStateException) {
                android.util.Log.w("LedgerSync", "Background scheduling unavailable", e)
            }
        }

    @Provides
    @Singleton
    fun provideDataStore(@ApplicationContext context: Context): DataStore<Preferences> = context.dataStore
}
