package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationPath
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.memory.journalDetail
import io.github.hvtklab.heroai.server.domain.social.model.JournalMessages
import io.github.hvtklab.heroai.server.domain.social.model.MajorEventMemory
import io.github.hvtklab.heroai.server.domain.social.model.NativeSocialRules
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.defaultStage
import io.github.hvtklab.heroai.server.domain.social.model.isPresent
import io.github.hvtklab.heroai.server.domain.social.model.observeRomanceToward
import io.github.hvtklab.heroai.server.domain.social.seeding.HistoricalRelationSeeder
import io.github.hvtklab.heroai.server.infra.database.entity.NativeOutgoingBaselineEntity
import io.github.hvtklab.heroai.server.logging.DiagLog

internal data class NativeOutgoingSyncDiff(
    val updatedRelationships: List<Relationship> = emptyList(),
    val updatedBaselines: List<NativeOutgoingBaselineEntity> = emptyList(),
    val invalidatedBaselines: List<NativeOutgoingBaselineEntity> = emptyList(),
    val memories: List<MajorEventMemory> = emptyList(),
    val legacyNegativeSweeps: Int = 0,
    val legacyPositiveFloors: Int = 0,
    val revokedGhostBonds: Int = 0,
    val liveDrops: Int = 0,
    val liveRises: Int = 0,
    val keptNativeBonds: Int = 0,
    val normalizedUnmarriedLovers: Int = 0,
    val restoredHostileStances: Int = 0,
) {
    val isEmpty: Boolean
        get() = updatedRelationships.isEmpty() && updatedBaselines.isEmpty() &&
            invalidatedBaselines.isEmpty() && memories.isEmpty()

    fun summaryLine(gameDay: Int): String? {
        if (legacyNegativeSweeps == 0 && legacyPositiveFloors == 0 && revokedGhostBonds == 0 &&
            liveDrops == 0 && liveRises == 0 && normalizedUnmarriedLovers == 0 && restoredHostileStances == 0
        ) {
            return null
        }
        return DiagLog.line(
            "native_outgoing_reconcile",
            "gameDay" to gameDay,
            "legacyNegativeSweeps" to legacyNegativeSweeps,
            "legacyPositiveFloors" to legacyPositiveFloors,
            "revokedGhostBonds" to revokedGhostBonds,
            "restoredHostileStances" to restoredHostileStances,
            "liveDrops" to liveDrops,
            "liveRises" to liveRises,
            "keptNativeBonds" to keptNativeBonds,
            "normalizedUnmarriedLovers" to normalizedUnmarriedLovers,
        )
    }
}

/**
 * Bidirectional baseline-tracked reconciler for directed `NPC <-> NPC` `nativeSocial.outgoingLevels`:
 * - **2.2A (Real native mutable bond):** Preserves existing native `SPOUSE`/`SWORN_BOND`/`BELOVED`/`LOVER`
 *   ("sự đã rồi") without forcing negative metrics onto an active native bond.
 * - **2.2B (Ghost bond):** When DB holds a mutable bond absent from a complete native `specialRelations`
 *   map (including dropped/stale commands from older mod versions, while guarding fresh same-day pending
 *   commands) and native `outgoingLevels` is hostile (`< 0`), revokes the ghost bond and applies native hostility.
 * - **2.2C (Legacy negative sweep):** First-time observation of a negative tier (`-6..-1`) overwrites
 *   stale positive/milder DB stances on that exact direction and enforces the negative `socialCompat` floor.
 * - **2.2D (Legacy positive floor):** First-time observation of a positive tier (`+1..+4`) raises the floor
 *   on that direction if DB is lower, preserving higher simulated scores.
 * - **2.2E (Blood kinship):** Preserves blood `specialRole` and `SAME_BLOOD` stage while applying negative
 *   or positive directional metrics independently.
 * - **Bidirectional live sync:** After baseline is recorded, unchanged native tiers respect simulation;
 *   native drops pull stance down (with `HOSTILITY_ESCALATED` journal), and native rises lift the floor
 *   (with `HOSTILITY_EASED` / `FRIENDSHIP_PROMOTED` journal).
 */
internal object NativeOutgoingReconciler {
    fun reconcile(
        campaignKey: String,
        playerHeroId: HeroId,
        gameDay: Int,
        heroes: List<HeroSnapshot>,
        deceasedHeroIds: Set<HeroId>?,
        existingRelationships: Map<HeroPair, Relationship>,
        existingBaselines: List<NativeOutgoingBaselineEntity>,
        protectedBondPairs: Set<HeroPair> = emptySet(),
        endedSwornPairs: Set<HeroPair> = emptySet(),
        severedSwornPairs: Set<HeroPair> = endedSwornPairs,
    ): NativeOutgoingSyncDiff {
        if (heroes.isEmpty()) return NativeOutgoingSyncDiff()

        val heroById = heroes.associateBy { it.heroId }
        val activeBaselines = existingBaselines.filter { !it.isReverted }
        val isInitialSweep = activeBaselines.isEmpty()
        val baselineByEdge = activeBaselines
            .associateByTo(linkedMapOf()) { HeroId(it.ownerId) to HeroId(it.partnerId) }

        val working = existingRelationships.toMutableMap()
        val touchedPairs = linkedSetOf<HeroPair>()
        val updatedBaselines = mutableListOf<NativeOutgoingBaselineEntity>()
        val invalidatedBaselines = mutableListOf<NativeOutgoingBaselineEntity>()
        val revertedHostileEdges = existingBaselines.asSequence()
            .filter { it.isReverted && it.lastObservedTier < 0 }
            .mapTo(hashSetOf()) { HeroId(it.ownerId) to HeroId(it.partnerId) }
        val memories = mutableListOf<MajorEventMemory>()

        var legacyNegativeSweeps = 0
        var legacyPositiveFloors = 0
        var revokedGhostBonds = 0
        var liveDrops = 0
        var liveRises = 0
        var keptNativeBonds = 0
        var normalizedUnmarriedLovers = 0
        var restoredHostileStances = 0

        fun isDeceased(heroId: HeroId): Boolean =
            deceasedHeroIds != null && heroId in deceasedHeroIds

        fun hasNativeBond(owner: HeroSnapshot, partnerId: HeroId): Boolean {
            val ownerBonds = owner.nativeSocial?.bonds
            if (ownerBonds?.sworn?.contains(partnerId) == true ||
                ownerBonds?.spouse?.contains(partnerId) == true ||
                ownerBonds.observeRomanceToward(partnerId).isPresent
            ) {
                return true
            }
            val partnerBonds = heroById[partnerId]?.nativeSocial?.bonds
            return partnerBonds?.sworn?.contains(owner.heroId) == true ||
                partnerBonds?.spouse?.contains(owner.heroId) == true ||
                partnerBonds.observeRomanceToward(owner.heroId).isPresent
        }

        for (pair in endedSwornPairs) {
            if (pair in protectedBondPairs || isDeceased(pair.heroA) || isDeceased(pair.heroB)) continue
            val current = working[pair]
            if (current?.bond != null) continue
            if (current != null) {
                val a = current.aToB
                val b = current.bToA
                val released = current.copy(
                    aToB = if (a.stage.path == RelationPath.SWORN_BROTHERHOOD) a.copy(stage = RelationStage.NONE) else a,
                    bToA = if (b.stage.path == RelationPath.SWORN_BROTHERHOOD) b.copy(stage = RelationStage.NONE) else b,
                )
                if (released != current) {
                    working[pair] = released
                    touchedPairs += pair
                }
            }
            for ((owner, partner) in listOf(pair.heroA to pair.heroB, pair.heroB to pair.heroA)) {
                val level = heroById[owner]?.nativeSocial?.outgoingLevels?.get(partner)?.level
                val edge = owner to partner
                val baseline = baselineByEdge[edge] ?: continue
                if (level == null && baseline.lastObservedTier < 0) {
                    baselineByEdge.remove(edge)
                    invalidatedBaselines += baseline
                }
            }
        }

        for (owner in heroes) {
            if (owner.heroId == playerHeroId) continue
            val outgoing = owner.nativeSocial?.outgoingLevels ?: continue
            val ownerBonds = owner.nativeSocial?.bonds
            val ownerBondsComplete = ownerBonds != null &&
                ownerBonds.sworn != null &&
                ownerBonds.romance != null &&
                ownerBonds.spouse != null

            for ((partnerId, nativeLevel) in outgoing) {
                if (partnerId == playerHeroId || partnerId == owner.heroId) continue
                val level = nativeLevel.level ?: continue
                if (level == RelationLevel.UNACQUAINTED) continue
                if (isDeceased(partnerId)) continue

                val edge = owner.heroId to partnerId
                val prevBaseline = baselineByEdge[edge]?.lastObservedTier
                val tier = level.tier
                val pair = HeroPair.of(owner.heroId, partnerId)
                var current = working[pair] ?: Relationship(pair = pair)
                val target = heroById[partnerId]

                // 2.2A: Keep established native mutable bonds intact.
                if (pair in protectedBondPairs || hasNativeBond(owner, partnerId)) {
                    keptNativeBonds++
                    if (prevBaseline != tier) {
                        val entity = NativeOutgoingBaselineEntity(campaignKey, owner.heroId.value, partnerId.value, tier, gameDay)
                        baselineByEdge[edge] = entity
                        updatedBaselines += entity
                    }
                    continue
                }

                // 2.2B: Revoke ghost mutable bond in DB when complete native bond slots lack it
                // and native outgoing level is hostile.
                if (current.bond != null &&
                    ownerBondsComplete &&
                    tier < 0
                ) {
                    current = current.copy(
                        bond = null,
                        aToB = current.aToB.copy(stage = RelationStage.NONE),
                        bToA = current.bToA.copy(stage = RelationStage.NONE),
                    )
                    revokedGhostBonds++
                }

                val currentStance = current.stanceOf(owner.heroId)
                val otherId = if (owner.heroId == pair.heroA) pair.heroB else pair.heroA
                val otherStance = current.stanceOf(otherId)

                if (pair in endedSwornPairs && current.bond == null && tier < 0 && tier == prevBaseline) {
                    // Native bond protection updated the baseline without applying hostility.
                    // Restore the already-observed stance once, at severance.
                    val updated = if (!currentStance.isHostile || currentStance.level.tier > tier) {
                        val seeded = NativeSocialRules.seedStanceFromLevel(level, owner, target, null)
                        restoredHostileStances++
                        applyNegativeStance(current, owner.heroId, seeded, level, otherStance, gameDay)
                    } else current
                    if (updated != current) {
                        working[pair] = updated
                        touchedPairs += pair
                    }
                    continue
                }
                if (prevBaseline == null) {
                    val seeded = NativeSocialRules.seedStanceFromLevel(level, owner, target, current.bond)
                    val updated = when {
                        tier < 0 -> {
                            // 2.2C / 2.2E: Overwrite stale positive or milder stance on this exact direction.
                            if (!currentStance.isHostile || currentStance.level.tier > tier) {
                                val next = applyNegativeStance(current, owner.heroId, seeded, level, otherStance, gameDay)
                                if (edge in revertedHostileEdges && pair in severedSwornPairs) {
                                    restoredHostileStances++
                                } else if (isInitialSweep) {
                                    legacyNegativeSweeps++
                                } else {
                                    liveDrops++
                                    if (target != null) {
                                        val delta = next.stanceOf(owner.heroId).metrics.favor - currentStance.metrics.favor
                                        memories += MajorEventMemory(
                                            category = MemoryCategory.CONFLICT,
                                            content = JournalMessages.hostilityEscalated(
                                                actor = HeroParam(owner.heroId, owner.name),
                                                target = HeroParam(target.heroId, target.name),
                                                level = level,
                                                favorDelta = delta,
                                            ),
                                            cityId = owner.cityId ?: target.cityId,
                                            participantIds = listOf(owner.heroId, target.heroId),
                                            primaryReasonCode = MemoryReasonCode.HOSTILITY_ESCALATED,
                                            reasonDetails = listOfNotNull(
                                                journalDetail("FAVOR", delta),
                                                journalDetail("STAGE", level.name),
                                                (owner.cityId ?: target.cityId)?.let { journalDetail("CITY", it.value) },
                                            ),
                                        )
                                    }
                                }
                                next
                            } else {
                                current
                            }
                        }

                        tier > 0 -> {
                            // 2.2D: Raise floor if DB is lower (never downgrade higher simulated score).
                            if (!currentStance.isHostile && currentStance.total < seeded.total) {
                                legacyPositiveFloors++
                                applyPositiveFloor(current, owner.heroId, seeded, level, otherStance, gameDay)
                            } else {
                                current
                            }
                        }

                        else -> current
                    }

                    if (updated != current || pair !in working) {
                        working[pair] = updated
                        touchedPairs += pair
                    }
                    val entity = NativeOutgoingBaselineEntity(campaignKey, owner.heroId.value, partnerId.value, tier, gameDay)
                    baselineByEdge[edge] = entity
                    updatedBaselines += entity
                } else if (tier < prevBaseline) {
                    // Live native drop (e.g. execution created Blood Feud or deepened hostility).
                    val seeded = NativeSocialRules.seedStanceFromLevel(level, owner, target, current.bond)
                    if (tier < 0 && (!currentStance.isHostile || currentStance.level.tier > tier)) {
                        val updated = applyNegativeStance(current, owner.heroId, seeded, level, otherStance, gameDay)
                        working[pair] = updated
                        touchedPairs += pair
                        liveDrops++
                        if (target != null) {
                            val delta = updated.stanceOf(owner.heroId).metrics.favor - currentStance.metrics.favor
                            memories += MajorEventMemory(
                                category = MemoryCategory.CONFLICT,
                                content = JournalMessages.hostilityEscalated(
                                    actor = HeroParam(owner.heroId, owner.name),
                                    target = HeroParam(target.heroId, target.name),
                                    level = level,
                                    favorDelta = delta,
                                ),
                                cityId = owner.cityId ?: target.cityId,
                                participantIds = listOf(owner.heroId, target.heroId),
                                primaryReasonCode = MemoryReasonCode.HOSTILITY_ESCALATED,
                                reasonDetails = listOfNotNull(
                                    journalDetail("FAVOR", delta),
                                    journalDetail("STAGE", level.name),
                                    (owner.cityId ?: target.cityId)?.let { journalDetail("CITY", it.value) },
                                ),
                            )
                        }
                    }
                    val entity = NativeOutgoingBaselineEntity(campaignKey, owner.heroId.value, partnerId.value, tier, gameDay)
                    baselineByEdge[edge] = entity
                    updatedBaselines += entity
                } else if (tier > prevBaseline) {
                    // Live native rise (e.g. story/scripted reconciliation or friendship boost in game).
                    val seeded = NativeSocialRules.seedStanceFromLevel(level, owner, target, current.bond)
                    if (currentStance.total < seeded.total) {
                        val updated = if (tier < 0) {
                            applyNegativeStance(current, owner.heroId, seeded, level, otherStance, gameDay)
                        } else {
                            applyPositiveFloor(current, owner.heroId, seeded, level, otherStance, gameDay)
                        }
                        working[pair] = updated
                        touchedPairs += pair
                        liveRises++
                        if (target != null) {
                            val updatedStance = updated.stanceOf(owner.heroId)
                            when {
                                currentStance.isHostile && updatedStance.level.tier > currentStance.level.tier -> {
                                    memories += MajorEventMemory(
                                        category = MemoryCategory.SOCIAL,
                                        content = JournalMessages.reconciliation(
                                            actor = HeroParam(owner.heroId, owner.name),
                                            target = HeroParam(target.heroId, target.name),
                                            level = updatedStance.level,
                                        ),
                                        cityId = owner.cityId ?: target.cityId,
                                        participantIds = listOf(owner.heroId, target.heroId),
                                        primaryReasonCode = MemoryReasonCode.HOSTILITY_EASED,
                                        reasonDetails = listOfNotNull(
                                            journalDetail("STAGE", updatedStance.level.name),
                                            (owner.cityId ?: target.cityId)?.let { journalDetail("CITY", it.value) },
                                        ),
                                    )
                                }

                                updatedStance.level.tier >= RelationLevel.FRIEND.tier &&
                                    updatedStance.level.tier > currentStance.level.tier -> {
                                    memories += MajorEventMemory(
                                        category = MemoryCategory.SOCIAL,
                                        content = JournalMessages.friendshipPromoted(
                                            actor = HeroParam(owner.heroId, owner.name),
                                            target = HeroParam(target.heroId, target.name),
                                            level = updatedStance.level,
                                        ),
                                        cityId = owner.cityId ?: target.cityId,
                                        participantIds = listOf(owner.heroId, target.heroId),
                                        primaryReasonCode = MemoryReasonCode.FRIENDSHIP_PROMOTED,
                                        reasonDetails = listOfNotNull(
                                            journalDetail("STAGE", updatedStance.level.name),
                                            (owner.cityId ?: target.cityId)?.let { journalDetail("CITY", it.value) },
                                        ),
                                    )
                                }
                            }
                        }
                    }
                    val entity = NativeOutgoingBaselineEntity(campaignKey, owner.heroId.value, partnerId.value, tier, gameDay)
                    baselineByEdge[edge] = entity
                    updatedBaselines += entity
                }
            }
        }

        // Normalize legacy/simulated unmarried NPC-NPC LOVER pairs to BELOVED; never overwrite directly confirmed native LOVER.
        val heroesWithLivingSpouse = hashSetOf<HeroId>()
        for (hero in heroes) {
            if (isDeceased(hero.heroId)) continue
            val spouses = hero.nativeSocial?.bonds?.spouse ?: continue
            for (partnerId in spouses) {
                if (!isDeceased(partnerId)) {
                    heroesWithLivingSpouse += hero.heroId
                    heroesWithLivingSpouse += partnerId
                }
            }
        }
        for (rel in working.values) {
            if (rel.bond == BondType.SPOUSE &&
                !isDeceased(rel.pair.heroA) &&
                !isDeceased(rel.pair.heroB)
            ) {
                heroesWithLivingSpouse += rel.pair.heroA
                heroesWithLivingSpouse += rel.pair.heroB
            }
        }
        val belovedStage = BondType.BELOVED.defaultStage()
        for ((pair, rel) in working.toList()) {
            if (rel.bond != BondType.LOVER || pair in protectedBondPairs) continue
            if (pair.heroA == playerHeroId || pair.heroB == playerHeroId) continue
            if (isDeceased(pair.heroA) || isDeceased(pair.heroB)) continue
            if (pair.heroA in heroesWithLivingSpouse || pair.heroB in heroesWithLivingSpouse) continue
            val confirmedNativeLover =
                heroById[pair.heroA]?.nativeSocial?.bonds?.romance?.get(pair.heroB) == BondType.LOVER ||
                    heroById[pair.heroB]?.nativeSocial?.bonds?.romance?.get(pair.heroA) == BondType.LOVER
            if (confirmedNativeLover) continue
            working[pair] = rel.copy(
                bond = BondType.BELOVED,
                aToB = if (rel.aToB.stage == RelationStage.LOVER) rel.aToB.copy(stage = belovedStage) else rel.aToB,
                bToA = if (rel.bToA.stage == RelationStage.LOVER) rel.bToA.copy(stage = belovedStage) else rel.bToA,
            )
            touchedPairs += pair
            normalizedUnmarriedLovers++
        }

        return NativeOutgoingSyncDiff(
            updatedRelationships = touchedPairs.mapNotNull { working[it] },
            updatedBaselines = updatedBaselines,
            invalidatedBaselines = invalidatedBaselines,
            memories = memories,
            legacyNegativeSweeps = legacyNegativeSweeps,
            legacyPositiveFloors = legacyPositiveFloors,
            revokedGhostBonds = revokedGhostBonds,
            liveDrops = liveDrops,
            liveRises = liveRises,
            keptNativeBonds = keptNativeBonds,
            normalizedUnmarriedLovers = normalizedUnmarriedLovers,
            restoredHostileStances = restoredHostileStances,
        )
    }

    private fun applyNegativeStance(
        current: Relationship,
        ownerId: HeroId,
        seeded: io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance,
        level: RelationLevel,
        otherStance: io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance,
        gameDay: Int,
    ): Relationship {
        val floor = NativeSocialRules.negativeSocialCompatFloor(level) ?: HistoricalRelationSeeder.RIVAL_SOCIAL_COMPAT
        val adjustedFloor = if (otherStance.level.tier >= RelationLevel.FRIEND.tier) {
            maxOf(floor, HistoricalRelationSeeder.ASYMMETRIC_HOSTILE_SOCIAL_COMPAT)
        } else {
            floor
        }
        return current
            .withStance(ownerId, seeded)
            .copy(
                compatibility = current.compatibility.copy(
                    social = minOf(current.compatibility.social, adjustedFloor),
                ),
                lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
            )
    }

    private fun applyPositiveFloor(
        current: Relationship,
        ownerId: HeroId,
        seeded: io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance,
        level: RelationLevel,
        otherStance: io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance,
        gameDay: Int,
    ): Relationship {
        val nextSocial = if (level.tier >= RelationLevel.FRIEND.tier && !otherStance.isHostile) {
            maxOf(current.compatibility.social, HistoricalRelationSeeder.FRIEND_SOCIAL_COMPAT)
        } else {
            current.compatibility.social
        }
        return current
            .withStance(ownerId, seeded)
            .copy(
                compatibility = current.compatibility.copy(social = nextSocial),
                lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
            )
    }
}
