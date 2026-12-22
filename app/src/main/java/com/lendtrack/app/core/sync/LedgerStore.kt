package com.lendtrack.app.core.sync

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/**
 * One borrower and all dependent rows form a consistency boundary. Wire values are
 * ordered JSON strings so RTDB cannot drop empty arrays or coerce decimal fields.
 * Never execute table names or column names supplied by a remote client.
 */
internal class LedgerStore(private val sql: SupportSQLiteDatabase) {
    private val tables = listOf("borrowers", "loans", "installments", "payments",
        "monthly_interest_charges", "late_penalties", "payment_allocations",
        "fee_allocations", "loan_adjustments", "activity_log")
    private val local = setOf("id_document_uri", "billing_address_document_uri", "sync_status", "server_id")
    private val columns = tables.associateWith { table ->
        sql.query("SELECT * FROM $table LIMIT 0").use { it.columnNames.toList() }
    }

    init {
        sql.execSQL("CREATE TABLE IF NOT EXISTS ledger_base (k TEXT PRIMARY KEY, body TEXT NOT NULL)")
    }

    fun baseline(): Map<String, String> = buildMap {
        sql.query("SELECT k,body FROM ledger_base").use {
            while (it.moveToNext()) put(it.getString(0), it.getString(1))
        }
    }

    fun acknowledge(key: String, body: String) {
        sql.execSQL("INSERT OR REPLACE INTO ledger_base VALUES (?,?)", arrayOf(key, body))
    }

    fun snapshot(): Map<String, String> {
        val groups = mutableMapOf<String, JSONObject>()
        val loans = mutableMapOf<String, String>()
        val payments = mutableMapOf<String, String>()
        for (table in tables) {
            val order = if (table == "fee_allocations") "payment_id,kind,target_id" else "id"
            sql.query("SELECT * FROM $table ORDER BY $order").use { c ->
                while (c.moveToNext()) {
                    val row = JSONObject()
                    for (name in columns.getValue(table).sorted()) {
                        val i = c.getColumnIndexOrThrow(name)
                        if (name in local || c.isNull(i)) continue
                        when (c.getType(i)) {
                            Cursor.FIELD_TYPE_INTEGER -> row.put(name, c.getLong(i))
                            Cursor.FIELD_TYPE_FLOAT -> row.put(name, c.getDouble(i))
                            else -> row.put(name, c.getString(i))
                        }
                    }
                    val key = when (table) {
                        "activity_log" -> "event_" + row.getString("id")
                        "borrowers" -> row.getString("id")
                        "payment_allocations", "fee_allocations" -> payments.getValue(row.getString("payment_id"))
                        "installments" -> loans.getValue(row.getString("loan_id"))
                        else -> row.getString("borrower_id")
                    }
                    if (table == "loans") loans[row.getString("id")] = key
                    if (table == "payments") payments[row.getString("id")] = key
                    groups.getOrPut(key) { JSONObject() }.accumulateRow(table, row)
                }
            }
        }
        return groups.mapValues { it.value.toString() }
    }

    private fun JSONObject.accumulateRow(table: String, row: JSONObject) {
        val rows = optJSONArray(table) ?: JSONArray().also { put(table, it) }
        rows.put(row)
    }

    fun replace(key: String, body: String) {
        val event = key.startsWith("event_")
        val root = if (event) "activity_log" else "borrowers"
        val id = if (event) key.removePrefix("event_") else key
        val old = ContentValues()
        if (!event) sql.query("SELECT * FROM borrowers WHERE id=?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) for (field in local.filter { it.endsWith("_uri") }) {
                old.put(field, c.getString(c.getColumnIndexOrThrow(field)))
                val path = field.removeSuffix("_uri") + "_firebase_path"
                old.put(path, c.getString(c.getColumnIndexOrThrow(path)))
            }
        }
        sql.delete(root, "id=?", arrayOf(id))
        if (body == DELETED) return
        val group = JSONObject(body)
        val roots = group.getJSONArray(root)
        require(roots.length() == 1 && roots.getJSONObject(0).getString("id") == id)
        for (table in tables) {
            val rows = group.optJSONArray(table) ?: continue
            require(event == (table == "activity_log"))
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val values = ContentValues()
                for (field in columns.getValue(table)) {
                    if (field == "sync_status") values.put(field, "SYNCED")
                    if (field !in local && !row.isNull(field)) values.put(field, row.getString(field))
                }
                if (table == "borrowers") {
                    for (field in local.filter { it.endsWith("_uri") }) {
                        val path = field.removeSuffix("_uri") + "_firebase_path"
                        if (row.optString(path, "") == old.getAsString(path).orEmpty())
                            values.put(field, old.getAsString(field))
                    }
                }
                check(sql.insert(table, SQLiteDatabase.CONFLICT_ABORT, values) != -1L)
            }
        }
    }

    fun markClean() {
        for (table in tables) if ("sync_status" in columns.getValue(table))
            sql.execSQL("UPDATE $table SET sync_status='SYNCED' WHERE sync_status!='SYNCED'")
        sql.execSQL("DELETE FROM sync_operations")
    }

    companion object { const val DELETED = "deleted" }
}
