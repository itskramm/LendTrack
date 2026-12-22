package com.lendtrack.app.core.sync

/** Absence is not a deletion on a new device. Only a recorded tombstone deletes remotely. */
internal data class LedgerMerge(
    val uploads: Map<String, String>,
    val downloads: Map<String, String>,
    val conflicts: Set<String>,
)

internal fun mergeLedger(base: Map<String, String>, local: Map<String, String>,
                         remote: Map<String, String>): LedgerMerge {
    val uploads = mutableMapOf<String, String>()
    val downloads = mutableMapOf<String, String>()
    val conflicts = mutableSetOf<String>()
    for (key in base.keys + local.keys + remote.keys) {
        val previous = base[key]
        val here = local[key] ?: if (previous != null) "deleted" else null
        val there = remote[key]
        when {
            here == there -> Unit
            there == previous && here != null -> uploads[key] = here
            here == previous && there != null -> downloads[key] = there
            else -> conflicts += key
        }
    }
    return LedgerMerge(uploads, downloads, conflicts)
}
