package com.lendtrack.app.core.sync

import androidx.room.withTransaction
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.*
import com.lendtrack.app.core.database.AccountDatabases
import com.lendtrack.app.core.database.LendTrackDatabase
import com.lendtrack.app.domain.model.SyncStatus
import java.time.LocalDateTime
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.tasks.await

@Singleton
class FirebaseSyncManager @Inject constructor(
    private val accounts: AccountDatabases,
    private val auth: FirebaseAuth,
    private val firebase: FirebaseDatabase,
    private val prefs: SyncPreferences,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val state = MutableStateFlow(SyncStatus.PENDING)
    val status = state.asStateFlow()
    private val detail = MutableStateFlow("Waiting for Firebase.")
    val message = detail.asStateFlow()
    private val synced = MutableStateFlow<String?>(null)
    val lastSync = synced.asStateFlow()

    val accountSuffix get() = auth.currentUser?.uid?.takeLast(6) ?: "Signed out"

    // A previous SYNCED state must never satisfy a later background request.
    private val tickets = java.util.concurrent.atomic.AtomicLong()
    private data class Completion(val uid: String, val ticket: Long, val retry: Boolean)
    private val completion = MutableStateFlow<Completion?>(null)

    suspend fun syncInBackground(pendingOnly: Boolean): Boolean {
        val uid = auth.currentUser?.uid ?: return true
        if (accounts.needsConfirmation(uid) || !prefs.syncEnabled.first()) return true
        if (pendingOnly && accounts.forAccount(uid).syncDao().observeUnsyncedCount().first() == 0)
            return true
        val ticket = tickets.incrementAndGet()
        onLocalWrite()
        val outcome = withTimeoutOrNull(70_000) {
            completion.filterNotNull().first { it.uid == uid && it.ticket >= ticket }
        }
        return auth.currentUser?.uid != uid || outcome?.retry == false
    }

    fun onLocalWrite() { requests.trySend(Unit) }

    fun start() {
        scope.launch {
            callbackFlow<String?> {
                val listener = FirebaseAuth.AuthStateListener { trySend(it.currentUser?.uid) }
                auth.addAuthStateListener(listener)
                awaitClose { auth.removeAuthStateListener(listener) }
            }.distinctUntilChanged().collectLatest { uid ->
                synced.value = null
                state.value = SyncStatus.PENDING
                detail.value = "Waiting for Firebase."
                if (uid != null) {
                    if (accounts.needsConfirmation(uid)) accounts.confirmed.first { it }
                    watch(uid)
                }
            }
        }
    }

    private suspend fun watch(uid: String) = coroutineScope {
        val db = accounts.forAccount(uid)
        val root = firebase.getReference("lendtrack").child(uid)
        val ledger = root.child("ledgerV8")
        val connected = firebase.getReference(".info/connected")
        val cancelled = java.util.concurrent.atomic.AtomicReference<DatabaseError?>(null)
        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) = onLocalWrite()
            override fun onCancelled(error: DatabaseError) {
                cancelled.set(error)
                onLocalWrite()
            }
        }
        ledger.addValueEventListener(listener)
        val online = MutableStateFlow(false)
        val connection = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                online.value = snapshot.value == true
                onLocalWrite()
            }
            override fun onCancelled(error: DatabaseError) { online.value = false }
        }
        connected.addValueEventListener(connection)
        launch { db.syncDao().observeUnsyncedCount().distinctUntilChanged().collect {
            if (it > 0) onLocalWrite()
        } }
        try {
            onLocalWrite()
            for (request in requests) {
                delay(250)
                if (auth.currentUser?.uid != uid) continue
                if (!prefs.syncEnabled.first()) {
                    state.value = SyncStatus.REQUIRES_ATTENTION
                    detail.value = "Synchronization is paused."
                    continue
                }
                val ticket = tickets.get()
                state.value = SyncStatus.PENDING
                detail.value = "Checking this account’s ledger…"
                try {
                    if (!online.value) {
                        detail.value = "Offline. Changes remain on this device until reconnection."
                        continue
                    }
                    // Firebase detaches a rejected listener permanently. Reattach on retry.
                    if (cancelled.getAndSet(null) != null) {
                        ledger.removeEventListener(listener)
                        ledger.addValueEventListener(listener)
                    }
                    state.value = SyncStatus.SYNCING
                    val conflicts = withTimeoutOrNull(45_000) {
                        reconcile(uid, db, root, ledger)
                    } ?: throw java.util.concurrent.TimeoutException()
                    cancelled.get()?.let { throw it.toException() }
                    if (!online.value || auth.currentUser?.uid != uid) {
                        state.value = SyncStatus.PENDING
                        detail.value = "Waiting for Firebase to reconnect."
                        continue
                    }
                    if (conflicts.isNotEmpty()) {
                        state.value = SyncStatus.REQUIRES_ATTENTION
                        detail.value = "Conflicting edits on ${conflicts.size} records. Both versions retained. Review before making further changes."
                    } else if (db.syncDao().observeUnsyncedCount().first() > 0) {
                        // A write arrived during the network round trip.
                        onLocalWrite()
                        continue
                    } else {
                        synced.value = LocalDateTime.now().toString()
                        state.value = SyncStatus.SYNCED
                        detail.value = "This device matched its Firebase ledger at the last check."
                    }
                    completion.value = Completion(uid, ticket, retry = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    state.value = SyncStatus.REQUIRES_ATTENTION
                    detail.value = when {
                        e is LegacyMismatch -> "Older cloud totals disagree. Sync the original device first and reconcile the old payments."
                        cancelled.get()?.code == DatabaseError.PERMISSION_DENIED ||
                            e.message?.contains("permission", ignoreCase = true) == true ->
                            "Firebase denied access. Check the signed-in account and Realtime Database rules for lendtrack/{uid}/ledgerV8."
                        e is java.util.concurrent.TimeoutException ->
                            "No Firebase confirmation yet. Keep this device online while the app retries."
                        e is android.database.SQLException || e is org.json.JSONException ->
                            "Could not restore the ledger on this device. Keep local data and check the database migration."
                        else -> "Sync incomplete. Local records retained. Check Firebase and retry."
                    }
                    completion.value = Completion(uid, ticket, retry = e !is LegacyMismatch)
                    delay(15_000)
                    onLocalWrite()
                }
            }
        } finally {
            ledger.removeEventListener(listener)
            connected.removeEventListener(connection)
        }
    }

    private suspend fun reconcile(uid: String, db: LendTrackDatabase,
                                  root: DatabaseReference, ledger: DatabaseReference): Set<String> {
        val snapshot = ledger.get().await()
        val remote = snapshot.children.associate { it.key!! to (it.value as String) }
        val legacy = if (remote.isEmpty()) root.get().await() else null
        val (base, local) = db.withTransaction {
            val store = LedgerStore(db.openHelper.writableDatabase)
            val base = store.baseline()
            if (legacy != null && base.isEmpty() && !legacy.hasChild("ledgerV8") &&
                db.syncDao().getRetryableOperations().none { it.operationType.name.startsWith("DELETE_") }) {
                store.importLegacy(legacy)
            }
            base to store.snapshot()
        }
        val plan = mergeLedger(base, local, remote)
        check(auth.currentUser?.uid == uid)
        if (plan.uploads.isNotEmpty()) {
            val success = CompletableDeferred<Boolean>()
            ledger.runTransaction(object : Transaction.Handler {
                override fun doTransaction(data: MutableData): Transaction.Result {
                    if (auth.currentUser?.uid != uid) return Transaction.abort()
                    for ((key, value) in plan.uploads) {
                        val child = data.child(key)
                        if (child.value != remote[key] && child.value != value) return Transaction.abort()
                        child.value = value
                    }
                    return Transaction.success(data)
                }
                override fun onComplete(error: DatabaseError?, committed: Boolean, data: DataSnapshot?) {
                    if (error != null) success.completeExceptionally(error.toException())
                    else success.complete(committed)
                }
            }, false)
            if (!success.await()) {
                onLocalWrite()
                throw IllegalStateException("Remote revision changed")
            }
        }
        check(auth.currentUser?.uid == uid)
        db.withTransaction {
            val store = LedgerStore(db.openHelper.writableDatabase)
            val current = store.snapshot()
            val expected = current.toMutableMap()
            for ((key, body) in remote + plan.uploads) {
                if (key in plan.conflicts) continue
                if (key in plan.downloads) {
                    if (current[key] != local[key]) continue
                    store.replace(key, body)
                    if (body == LedgerStore.DELETED) expected.remove(key) else expected[key] = body
                }
                store.acknowledge(key, body)
            }
            check(store.snapshot() == expected) { "Incomplete ledger restore" }
            if (local == current && plan.conflicts.isEmpty()) store.markClean()
            if (local != current) onLocalWrite()
        }
        return plan.conflicts
    }
}
