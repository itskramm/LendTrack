package com.lendtrack.app

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.lendtrack.app.core.database.LendTrackDatabase
import com.lendtrack.app.core.database.entities.*
import com.lendtrack.app.core.sync.LedgerStore
import com.lendtrack.app.core.sync.SyncTrigger
import com.lendtrack.app.data.repository.PaymentRepository
import com.lendtrack.app.domain.model.*
import java.time.LocalDate
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LedgerRoundTripTest {
    private fun device() = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(), LendTrackDatabase::class.java
    ).build()

    private fun repository(db: LendTrackDatabase) = PaymentRepository(
        db, db.paymentDao(), db.loanDao(), db.installmentDao(), db.monthlyInterestChargeDao(),
        db.latePenaltyDao(), db.syncDao(), SyncTrigger {}
    )

    @Test fun mixedPaymentSurvivesRestoreAndUndo() = runBlocking {
        val a = device()
        val b = device()
        try {
            val now = LocalDateTime.now()
            val day = LocalDate.now()
            a.borrowerDao().insert(BorrowerEntity("b", "Example", "000",
                createdAt = now, updatedAt = now, idDocumentUri = "file:///local-only"))
            a.loanDao().insert(LoanEntity("l", "b", 1500.0, 0.0, day, day, 1,
                PaymentFrequency.MONTHLY, createdAt = now, updatedAt = now))
            a.installmentDao().insertAll(listOf(InstallmentEntity("i", "l", 1, day, 1500.0)))
            a.latePenaltyDao().insert(LatePenaltyEntity("p", "l", "b", "i", 100.0,
                penaltyDate = day, createdAt = now))
            a.monthlyInterestChargeDao().insert(MonthlyInterestChargeEntity("m", "l", "b",
                50.0, chargeDate = day, createdAt = now))
            val repo = repository(a)
            val preview = repo.previewPaymentAllocation("l", 300.0)
            assertEquals(0.0, preview.overpayment, 0.001)
            assertEquals(1350.0, preview.balanceAfter, 0.001)
            suspend fun pay() = repo.recordPayment("l", "b", 300.0, day, PaymentMethod.CASH,
                idempotencyKey = "test")
            val id = pay()
            assertEquals(id, pay())
            assertEquals(2, a.paymentDao().fees(id).size)
            assertEquals(1, a.paymentDao().getAllocations(id).size)
            val wire = a.withTransaction { LedgerStore(a.openHelper.writableDatabase).snapshot() }
            assertFalse(wire.toString().contains("local-only"))
            b.withTransaction {
                val store = LedgerStore(b.openHelper.writableDatabase)
                wire.forEach { (key, body) -> store.replace(key, body) }
                assertEquals(wire, store.snapshot())
            }
            repository(b).reversePayment(id, "correction")
            repo.deletePayment(id, "correction")
            for (db in listOf(a, b)) {
                assertEquals(0.0, db.installmentDao().getById("i")!!.amountPaid, 0.001)
                assertEquals(100.0, db.latePenaltyDao().getUnpaidTotal("l"), 0.001)
                assertEquals(50.0, db.monthlyInterestChargeDao().getUnpaidTotal("l"), 0.001)
            }
        } finally {
            a.close()
            b.close()
        }
    }
}
