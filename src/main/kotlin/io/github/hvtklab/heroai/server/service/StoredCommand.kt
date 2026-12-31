package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.server.domain.social.model.parseLegacySpecialRelationOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject

/** Normalizes legacy `relationType` payloads into the 2.2 `relation` (`BondType`) field. */
internal fun decodeStoredCommand(payload: String): ServerCommand {
    val command = ContractJson.parseToJsonElement(payload).jsonObject
    val legacyRelation = command["relationType"] as? JsonPrimitive
    val normalized = if (command["type"] == JsonPrimitive("set_relation") && legacyRelation?.isString == true) {
        val special = parseLegacySpecialRelationOrNull(legacyRelation.content)
        if (special != null) {
            JsonObject((command - "relationType") + ("relation" to JsonPrimitive(special.name)))
        } else {
            command
        }
    } else {
        command
    }
    val wire = if ("_kinship" in normalized) JsonObject(normalized - "_kinship" - "_refused") else normalized
    return ContractJson.decodeFromJsonElement(wire)
}

// These fields are local to pending_commands. Never expose row IDs to Bridge.
internal fun encodeStoredCommand(command: ServerCommand, repair: KinshipRepair?): String {
    if (repair == null) return ContractJson.encodeToString<ServerCommand>(command)
    val json = ContractJson.encodeToJsonElement<ServerCommand>(command).jsonObject
    return JsonObject(json + ("_kinship" to ContractJson.encodeToJsonElement(repair))).toString()
}

internal fun storedRepair(payload: String): KinshipRepair? =
    ContractJson.parseToJsonElement(payload).jsonObject["_kinship"]?.let {
        ContractJson.decodeFromJsonElement<KinshipRepair>(it)
    }

internal fun refusedRepair(payload: String): String =
    JsonObject(ContractJson.parseToJsonElement(payload).jsonObject + ("_refused" to JsonPrimitive(true))).toString()
