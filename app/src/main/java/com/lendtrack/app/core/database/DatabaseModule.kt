package com.lendtrack.app.core.database

import android.content.Context
import androidx.room.Room
import com.lendtrack.app.core.database.migrations.MIGRATION_1_2
import com.lendtrack.app.core.database.migrations.MIGRATION_2_3
import com.lendtrack.app.core.database.migrations.MIGRATION_3_4
import com.lendtrack.app.core.database.migrations.MIGRATION_4_5
import com.lendtrack.app.core.database.migrations.MIGRATION_5_6
import com.lendtrack.app.core.database.migrations.MIGRATION_6_7
import com.lendtrack.app.core.database.migrations.MIGRATION_7_8
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    fun provideDatabase(accounts: AccountDatabases): LendTrackDatabase = accounts.current()

    @Provides fun provideBorrowerDao(db: LendTrackDatabase)    = db.borrowerDao()
    @Provides fun provideLoanDao(db: LendTrackDatabase)        = db.loanDao()
    @Provides fun provideInstallmentDao(db: LendTrackDatabase) = db.installmentDao()
    @Provides fun providePaymentDao(db: LendTrackDatabase)     = db.paymentDao()
    @Provides fun provideSyncDao(db: LendTrackDatabase)        = db.syncDao()
    @Provides fun provideMonthlyInterestChargeDao(db: LendTrackDatabase) = db.monthlyInterestChargeDao()
    @Provides fun provideLatePenaltyDao(db: LendTrackDatabase) = db.latePenaltyDao()
}

/** Keep a separate Room connection and outbox per account, including across sign-outs. */
@Singleton
class AccountDatabases @javax.inject.Inject constructor(
    @ApplicationContext private val context: Context,
    private val auth: com.google.firebase.auth.FirebaseAuth,
) {
    private val open = mutableMapOf<String, LendTrackDatabase>()
    private val owners = context.getSharedPreferences("database_owners", Context.MODE_PRIVATE)

    // Never let the next person who signs in claim an unidentified pre-upgrade file.
    init {
        if (!owners.contains("legacy")) {
            val owner = if (context.getDatabasePath(LendTrackDatabase.DATABASE_NAME).exists())
                auth.currentUser?.uid.orEmpty() else ""
            check(owners.edit().putString("legacy", owner).commit())
        }
    }

    val confirmed = kotlinx.coroutines.flow.MutableStateFlow(owners.getBoolean("confirmed", false))

    fun needsConfirmation(uid: String) = !confirmed.value && uid == owners.getString("legacy", null)

    fun confirm(uid: String) {
        check(uid == auth.currentUser?.uid && needsConfirmation(uid))
        check(owners.edit().putBoolean("confirmed", true).commit())
        confirmed.value = true
    }

    fun current() = forAccount(auth.currentUser?.uid?.takeUnless { needsConfirmation(it) })

    @Synchronized
    fun forAccount(uid: String?): LendTrackDatabase = open.getOrPut(uid.orEmpty()) {
        val name = when {
            uid == null -> "signed-out.db"
            uid == owners.getString("legacy", null) -> LendTrackDatabase.DATABASE_NAME
            else -> "account-" + android.util.Base64.encodeToString(uid.toByteArray(),
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP) + ".db"
        }
        Room.databaseBuilder(context, LendTrackDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
                MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
            .build()
    }
}
