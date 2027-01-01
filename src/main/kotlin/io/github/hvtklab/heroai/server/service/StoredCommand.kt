package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.server.domain.social.model.LegacySpecialRelationDecoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** Normalizes legacy `relationType` payloads into the `relation` (`BondType`) field. */
internal fun decodeStoredCommand(payload: String): ServerCommand {
    val command = ContractJson.parseToJsonElement(payload).jsonObject
    val legacyRelation = command["relationType"] as? JsonPrimitive
    val normalized = if (command["type"] == JsonPrimitive("set_relation") && legacyRelation?.isString == true) {
        val bond = LegacySpecialRelationDecoder.decodeBondOrNull(legacyRelation.content)
        if (bond != null) {
            JsonObject((command - "relationType") + ("relation" to JsonPrimitive(bond.name)))
        } else {
            command
        }
    } else {
        command
    }
    val wire = if ("_kinship" in normalized || "_refused" in normalized || "_invalidated" in normalized) {
        JsonObject(normalized - "_kinship" - "_refused" - "_invalidated" - "_invalidatedReason")
    } else {
        normalized
    }
    return ContractJson.decodeFromJsonElement(wire)
}

// These fields are local to pending_commands. Never expose episode IDs to Bridge.
internal fun encodeStoredCommand(command: ServerCommand, repair: KinshipRepair?): String {
    if (repair == null) return ContractJson.encodeToString<ServerCommand>(command)
    val json = ContractJson.encodeToJsonElement<ServerCommand>(command).jsonObject
    return JsonObject(json + ("_kinship" to ContractJson.encodeToJsonElement(repair))).toString()
}

internal fun storedRepair(payload: String): KinshipRepair? {
    val obj = ContractJson.parseToJsonElement(payload).jsonObject
    if (obj["_invalidated"] == JsonPrimitive(true)) return null
    return obj["_kinship"]?.let {
        ContractJson.decodeFromJsonElement<KinshipRepair>(it)
    }
}

internal fun refusedRepair(payload: String): String =
    JsonObject(ContractJson.parseToJsonElement(payload).jsonObject + ("_refused" to JsonPrimitive(true))).toString()
