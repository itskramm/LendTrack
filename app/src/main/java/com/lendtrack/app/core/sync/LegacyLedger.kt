package com.lendtrack.app.core.sync

import com.google.firebase.database.DataSnapshot
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

internal class LegacyMismatch : IllegalStateException()

/** The old uploader omitted partial fee amounts and sometimes installment updates.
 * Reject inconsistent cloud-only loans instead of guessing what the lender collected.
 */
internal fun LedgerStore.importLegacy(root: DataSnapshot) {
    val existing = snapshot()
    val groups = mutableMapOf<String, JSONObject>()
    val owners = mutableMapOf<String, String>()
    val paid = mutableMapOf<String, Double>()
    val applied = mutableMapOf<String, Double>()
    fun add(table: String, source: DataSnapshot) {
        val row = JSONObject()
        for (field in source.children) {
            val name = field.key!!.replace(Regex("[A-Z]")) { "_" + it.value.lowercase() }
            if (name == "owner_uid") continue
            val value = field.value
            row.put(name, if (value is Boolean) (if (value) 1 else 0) else value)
        }
        val id = row.getString("id")
        val loan = row.optString("loan_id")
        val owner = when (table) {
            "borrowers" -> id
            "installments" -> owners[loan] ?: throw LegacyMismatch()
            else -> row.getString("borrower_id")
        }
        if (table == "loans") owners[id] = owner
        if (owner in existing) return
        if (table == "late_penalties" || table == "monthly_interest_charges")
            row.put("amount_paid", if (row.optInt("is_paid") == 1) row.getDouble("amount") else 0.0)
        if (row.has("amount_paid")) applied[loan] = (applied[loan] ?: 0.0) + row.getDouble("amount_paid")
        if (table == "payments" && row.optInt("is_reversed") == 0)
            paid[loan] = (paid[loan] ?: 0.0) + row.getDouble("amount")
        val group = groups.getOrPut(owner) { JSONObject() }
        val rows = group.optJSONArray(table) ?: JSONArray().also { group.put(table, it) }
        rows.put(row)
    }
    for ((node, table) in mapOf("borrowers" to "borrowers", "loans" to "loans",
        "payments" to "payments", "monthly_charges" to "monthly_interest_charges",
        "penalties" to "late_penalties")) {
        root.child(node).children.forEach { add(table, it) }
    }
    for (loan in root.child("installments").children)
        loan.children.forEach { add("installments", it) }
    for (id in paid.keys + applied.keys)
        if (abs((paid[id] ?: 0.0) - (applied[id] ?: 0.0)) > 0.005) throw LegacyMismatch()
    for ((key, body) in groups) replace(key, body.toString())
}
