package com.lendtrack.app

import com.lendtrack.app.core.sync.mergeLedger
import org.junit.Assert.*
import org.junit.Test

class LedgerMergeTest {
    private val old = mapOf("a" to "initial")
    private val updated = mapOf("a" to "paid")
    private val none = emptyMap<String, String>()

    @Test fun freshDeviceRestores() {
        assertEquals(old, mergeLedger(none, none, old).downloads)
    }

    @Test fun offlineEditUploadsOnReconnect() {
        assertEquals(updated, mergeLedger(old, updated, old).uploads)
    }

    @Test fun retryAfterCommitDoesNotDuplicate() {
        val result = mergeLedger(old, updated, updated)
        assertTrue(result.uploads.isEmpty() && result.conflicts.isEmpty())
    }

    @Test fun concurrentPaymentAndDeletionNeedReview() {
        val result = mergeLedger(old, updated, mapOf("a" to "deleted"))
        assertEquals(setOf("a"), result.conflicts)
        assertTrue(result.uploads.isEmpty() && result.downloads.isEmpty())
    }

    @Test fun differentBorrowersMerge() {
        val other = mapOf("b" to "new")
        val result = mergeLedger(old, updated, old + other)
        assertEquals(updated, result.uploads)
        assertEquals(other, result.downloads)
    }

    @Test fun deletionIsExplicit() {
        val tombstone = mapOf("a" to "deleted")
        assertEquals(tombstone, mergeLedger(old, none, old).uploads)
        assertEquals(tombstone, mergeLedger(old, old, tombstone).downloads)
        assertTrue(mergeLedger(tombstone, none, tombstone).uploads.isEmpty())
        assertEquals(setOf("a"), mergeLedger(old, old, none).conflicts)
    }
}
