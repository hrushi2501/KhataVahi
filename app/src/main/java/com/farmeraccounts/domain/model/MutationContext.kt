package com.farmeraccounts.domain.model

import java.util.UUID

/** Stable identity for one intended local action, separate from its cloud request identity. */
data class MutationContext(val actionId: String) {
    init {
        require(UUID.fromString(actionId).toString() == actionId) { "Action identity must be a UUID" }
    }
}
