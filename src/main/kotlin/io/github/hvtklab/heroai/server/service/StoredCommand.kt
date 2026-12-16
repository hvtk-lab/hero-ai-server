package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.server.infra.database.parseLegacyRelationType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject

/** v1.1.0 persisted command payloads independently of Room's relation column converter. */
internal fun decodeStoredCommand(payload: String): ServerCommand {
    val command = ContractJson.parseToJsonElement(payload).jsonObject
    val relation = command["relationType"] as? JsonPrimitive
    val normalized = if (command["type"] == JsonPrimitive("set_relation") && relation?.isString == true) {
        val type = parseLegacyRelationType(relation.content)
        JsonObject(command + ("relationType" to JsonPrimitive(type.name)))
    } else {
        command
    }
    return ContractJson.decodeFromJsonElement(normalized)
}
