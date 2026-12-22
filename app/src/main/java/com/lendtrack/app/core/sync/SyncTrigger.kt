package com.lendtrack.app.core.sync

/** Room keeps pending writes durable. The manager also observes reconnections. */
fun interface SyncTrigger {
    fun onLocalWrite()
}
