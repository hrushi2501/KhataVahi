package com.farmeraccounts.presentation.base

import com.farmeraccounts.data.repository.LocalActionRunner
import com.farmeraccounts.domain.model.MutationContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import java.util.UUID

/** Local action identity is independent of cloud request identity and payment amount/date. */
internal class FormAction(private val runner: LocalActionRunner?) {
    private var context = MutationContext(UUID.randomUUID().toString())
    fun bind(id: String) { context = MutationContext(id) }
    suspend fun execute(command: JsonElement, save: suspend () -> JsonElement = { JsonNull }): JsonElement =
        runner?.execute(context, command, save) ?: save()
}
