package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.server.domain.social.model.toSpecialRelationTypeOrNull
import io.github.hvtklab.heroai.server.infra.database.parseLegacyRelationType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject

/** Normalizes legacy `relationType` payloads into the 2.2 `relation` (`SpecialRelationType`) field. */
internal fun decodeStoredCommand(payload: String): ServerCommand {
    val command = ContractJson.parseToJsonElement(payload).jsonObject
    val legacyRelation = command["relationType"] as? JsonPrimitive
    val normalized = if (command["type"] == JsonPrimitive("set_relation") && legacyRelation?.isString == true) {
        val special = parseLegacyRelationType(legacyRelation.content).toSpecialRelationTypeOrNull()
        if (special != null) {
            JsonObject((command - "relationType") + ("relation" to JsonPrimitive(special.name)))
        } else {
            command
        }
    } else {
        command
    }
    return ContractJson.decodeFromJsonElement(normalized)
}
