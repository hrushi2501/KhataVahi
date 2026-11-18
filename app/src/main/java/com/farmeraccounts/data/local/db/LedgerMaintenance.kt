package com.farmeraccounts.data.local.db

import kotlinx.coroutines.sync.Mutex

/** Serializes full sync runs with the final restore commit, never with document picker interaction. */
object LedgerMaintenance { val mutex = Mutex() }
