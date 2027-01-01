package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.ParentalRole
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import kotlinx.serialization.Serializable

/** Distinct node types so anonymous intermediaries can never be confused with native heroes. */
sealed interface GenealogyNode {
    val id: String

    data class NativeHero(override val id: String) : GenealogyNode {
        init {
            require(id.isNotBlank()) { "Native hero ID must not be blank" }
            require(!CuratedGenealogyCatalogue.isPlaceholderId(id)) {
                "Native hero ID must not use placeholder prefix: $id"
            }
        }
    }

    data class Anonymous(override val id: String) : GenealogyNode {
        init {
            require(CuratedGenealogyCatalogue.isPlaceholderId(id)) {
                "Anonymous node ID must use placeholder: prefix: $id"
            }
        }
    }
}

/** One reviewed curated parent link (`child -> parent`). */
data class CuratedParentLink(
    val child: GenealogyNode,
    val parent: GenealogyNode,
    val parentalRole: ParentalRole = ParentalRole.FATHER,
) {
    init {
        require(parentalRole == ParentalRole.FATHER || parentalRole == ParentalRole.MOTHER) {
            "Curated parent link requires explicit FATHER or MOTHER role: $child -> $parent"
        }
    }
}

/**
 * Static, code-versioned curated historical genealogy applied only on read for verified vanilla campaigns.
 *
 * Curated edges carry [FamilyEvidenceSource.CURATED_HISTORICAL], are never written to `family_evidence_edges`,
 * and never expose anonymous nodes as actors, command targets, roster entries, or player-facing names.
 */
data class CuratedGenealogyCatalogue(
    val version: String,
    val familyName: String,
    val clanId: String,
    val anchorHeroIds: Set<String>,
    val links: List<CuratedParentLink>,
    val sourceCitations: List<String>,
    val reviewNotes: String,
    val requiredFatherLinks: List<Pair<String, String>> = emptyList(),
    val requiredSiblingPairs: List<Pair<String, String>> = emptyList(),
    val noFatherAnchors: Set<String> = emptySet(),
    val id: String = version,
    val legacyVariants: List<CuratedGenealogyCatalogue> = emptyList(),
) {
    init {
        validate()
    }

    /** Validates collisions, self-loops, cycles, conflicting parentage, and unnecessary anonymous nodes. */
    fun validate(knownRealHeroIds: Set<String> = emptySet()) {
        val nativeIds = anchorHeroIds + knownRealHeroIds
        val anonymousNodes = linkedSetOf<String>()
        val fathersByChild = linkedMapOf<String, MutableSet<String>>()
        val mothersByChild = linkedMapOf<String, MutableSet<String>>()
        val parentsByChild = linkedMapOf<String, MutableSet<String>>()
        val undirectedAdj = linkedMapOf<String, MutableSet<String>>()
        val realNodesInLinks = linkedSetOf<String>()

        for (link in links) {
            require(link.child.id != link.parent.id) {
                "Curated genealogy $version has self-loop on ${link.child.id}"
            }
            for (node in listOf(link.child, link.parent)) {
                when (node) {
                    is GenealogyNode.Anonymous -> {
                        require(node.id !in nativeIds) {
                            "Curated genealogy $version placeholder ${node.id} collides with native hero ID"
                        }
                        anonymousNodes += node.id
                    }
                    is GenealogyNode.NativeHero -> realNodesInLinks += node.id
                }
            }
            parentsByChild.getOrPut(link.child.id) { linkedSetOf() }.add(link.parent.id)
            when (link.parentalRole) {
                ParentalRole.FATHER -> fathersByChild.getOrPut(link.child.id) { linkedSetOf() }.add(link.parent.id)
                ParentalRole.MOTHER -> mothersByChild.getOrPut(link.child.id) { linkedSetOf() }.add(link.parent.id)
                ParentalRole.UNSPECIFIED -> Unit
            }
            undirectedAdj.getOrPut(link.child.id) { linkedSetOf() }.add(link.parent.id)
            undirectedAdj.getOrPut(link.parent.id) { linkedSetOf() }.add(link.child.id)
        }

        for ((child, fathers) in fathersByChild) {
            require(fathers.size <= 1) {
                "Curated genealogy $version assigns multiple fathers to $child: $fathers"
            }
        }
        for ((child, mothers) in mothersByChild) {
            require(mothers.size <= 1) {
                "Curated genealogy $version assigns multiple mothers to $child: $mothers"
            }
        }
        for ((child, parents) in parentsByChild) {
            require(parents.size <= 2) {
                "Curated genealogy $version assigns more than two parents to $child: $parents"
            }
            val fatherSet = fathersByChild[child].orEmpty()
            val motherSet = mothersByChild[child].orEmpty()
            require((fatherSet intersect motherSet).isEmpty()) {
                "Curated genealogy $version assigns dual parental role for $child"
            }
        }

        // Cycle check on child -> parent directed edges.
        val state = hashMapOf<String, Int>() // 0 = unvisited, 1 = visiting, 2 = done
        fun dfsCycle(node: String) {
            state[node] = 1
            for (parent in parentsByChild[node].orEmpty()) {
                when (state[parent] ?: 0) {
                    1 -> throw IllegalArgumentException("Curated genealogy $version contains cycle through $node -> $parent")
                    0 -> dfsCycle(parent)
                }
            }
            state[node] = 2
        }
        for (node in parentsByChild.keys.sorted()) {
            if ((state[node] ?: 0) == 0) dfsCycle(node)
        }

        // Every anonymous node must connect at least two distinct neighbors and be useful between real heroes.
        for (anonId in anonymousNodes) {
            val degree = undirectedAdj[anonId]?.size ?: 0
            require(degree >= 2) {
                "Curated genealogy $version has unnecessary anonymous node $anonId (degree=$degree)"
            }
            val reachableReal = hashSetOf<String>()
            val visited = hashSetOf(anonId)
            val queue = ArrayDeque<String>()
            queue.add(anonId)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                for (next in undirectedAdj[cur].orEmpty()) {
                    if (!visited.add(next)) continue
                    if (next in realNodesInLinks) reachableReal += next
                    queue.add(next)
                }
            }
            require(reachableReal.size >= 2) {
                "Curated genealogy $version anonymous node $anonId does not connect at least two real heroes"
            }
        }
    }

    /** Materializes read-only virtual edges for the kinship resolver; never persisted to SQLite. */
    fun toReadOnlyEdges(campaignKey: String): List<FamilyEvidenceEdgeEntity> = links.map { link ->
        val (slot, role) = when (link.parentalRole) {
            ParentalRole.FATHER -> FamilyEvidenceSlot.FATHERS to FamilyEdgeRole.FATHER
            ParentalRole.MOTHER -> FamilyEvidenceSlot.MOTHERS to FamilyEdgeRole.MOTHER
            ParentalRole.UNSPECIFIED -> error("Curated link must have explicit parental role")
        }
        FamilyEvidenceEdgeEntity(
            campaignKey = campaignKey,
            ownerId = link.child.id,
            targetId = link.parent.id,
            source = FamilyEvidenceSource.CURATED_HISTORICAL,
            slot = slot,
            role = role,
            observedDay = 0,
            endedDay = null,
            isReverted = false,
        )
    }

    companion object {
        const val PLACEHOLDER_PREFIX = "placeholder:"
        const val CAO_V1_VERSION = "cao-v1"

        const val CAO_GENTRY_ID = "GI100715"
        const val CAO_SONG_ID = "WJ10819"
        const val CAO_CAO_ID = "WJ10001"
        const val CAO_DE_ID = "WJ10816"
        const val CAO_REN_ID = "WJ10036"
        const val CAO_CHUN_ID = "WJ10137"

        const val CAO_GRANDPARENT_ID = "placeholder:cao-gp-1"
        const val CAO_BRANCH_PARENT_ID = "placeholder:cao-p-2"

        val CAO_ANCHOR_HERO_IDS: Set<String> = linkedSetOf(
            CAO_SONG_ID,
            CAO_CAO_ID,
            CAO_DE_ID,
            CAO_REN_ID,
            CAO_CHUN_ID,
        )

        /**
         * Approved simulation reconstruction linking Cao Song (`WJ10819`) and the branch parent of
         * Cao Ren (`WJ10036`) and Cao Chun (`WJ10137`) to a shared anonymous grandparent.
         */
        val CAO_V1 = CuratedGenealogyCatalogue(
            version = CAO_V1_VERSION,
            familyName = "Cao of Pei",
            clanId = CAO_GENTRY_ID,
            anchorHeroIds = CAO_ANCHOR_HERO_IDS,
            requiredFatherLinks = listOf(
                CAO_CAO_ID to CAO_SONG_ID,
                CAO_DE_ID to CAO_SONG_ID,
            ),
            requiredSiblingPairs = listOf(
                CAO_CAO_ID to CAO_DE_ID,
                CAO_REN_ID to CAO_CHUN_ID,
            ),
            noFatherAnchors = linkedSetOf(CAO_SONG_ID, CAO_REN_ID, CAO_CHUN_ID),
            links = listOf(
                CuratedParentLink(
                    child = GenealogyNode.NativeHero(CAO_SONG_ID),
                    parent = GenealogyNode.Anonymous(CAO_GRANDPARENT_ID),
                    parentalRole = ParentalRole.FATHER,
                ),
                CuratedParentLink(
                    child = GenealogyNode.Anonymous(CAO_BRANCH_PARENT_ID),
                    parent = GenealogyNode.Anonymous(CAO_GRANDPARENT_ID),
                    parentalRole = ParentalRole.FATHER,
                ),
                CuratedParentLink(
                    child = GenealogyNode.NativeHero(CAO_REN_ID),
                    parent = GenealogyNode.Anonymous(CAO_BRANCH_PARENT_ID),
                    parentalRole = ParentalRole.FATHER,
                ),
                CuratedParentLink(
                    child = GenealogyNode.NativeHero(CAO_CHUN_ID),
                    parent = GenealogyNode.Anonymous(CAO_BRANCH_PARENT_ID),
                    parentalRole = ParentalRole.FATHER,
                ),
            ),
            sourceCitations = listOf(
                "Records of the Three Kingdoms, vol. 9 (Cao Ren described as Cao Cao's younger cousin)",
                "Records of the Three Kingdoms, vol. 1 (Cao Song's adoption and uncertain birth family)",
            ),
            reviewNotes = "Shared anonymous grandparent and branch parent are an approved #68 simulation " +
                "reconstruction for verified vanilla scenarios; they do not claim a confirmed historical name.",
        )

        fun isPlaceholderId(id: String): Boolean = id.startsWith(PLACEHOLDER_PREFIX)
    }
}

@Serializable
private data class CuratedFatherRequirementDto(val child: String, val father: String)

@Serializable
private data class CuratedLinkDto(val child: String, val parent: String, val role: String = "FATHER")

@Serializable
private data class CuratedGenealogyPackDto(
    val id: String,
    val version: String,
    val familyName: String,
    val clanId: String,
    val anchorHeroIds: List<String>,
    val requiredFatherLinks: List<CuratedFatherRequirementDto> = emptyList(),
    val requiredSiblingPairs: List<List<String>> = emptyList(),
    val noFatherAnchors: List<String> = emptyList(),
    val curatedLinks: List<CuratedLinkDto>,
    val sourceCitations: List<String>,
    val reviewNotes: String,
    val legacyVariants: List<CuratedGenealogyPackDto> = emptyList(),
) {
    fun toCatalogue(sourceFile: String = version): CuratedGenealogyCatalogue {
        fun nodeOf(id: String): GenealogyNode =
            if (CuratedGenealogyCatalogue.isPlaceholderId(id)) GenealogyNode.Anonymous(id)
            else GenealogyNode.NativeHero(id)

        require(id.isNotBlank()) { "Curated genealogy pack $sourceFile has blank id" }
        return CuratedGenealogyCatalogue(
            id = id,
            version = version,
            familyName = familyName,
            clanId = clanId,
            anchorHeroIds = anchorHeroIds.toCollection(linkedSetOf()),
            requiredFatherLinks = requiredFatherLinks.map { it.child to it.father },
            requiredSiblingPairs = requiredSiblingPairs.map { pair ->
                require(pair.size == 2) { "Sibling pair must have 2 hero IDs in $sourceFile ($version): $pair" }
                pair[0] to pair[1]
            },
            noFatherAnchors = noFatherAnchors.toCollection(linkedSetOf()),
            links = curatedLinks.map { link ->
                CuratedParentLink(
                    child = nodeOf(link.child),
                    parent = nodeOf(link.parent),
                    parentalRole = ParentalRole.valueOf(link.role),
                )
            },
            sourceCitations = sourceCitations,
            reviewNotes = reviewNotes,
            legacyVariants = legacyVariants.map { it.toCatalogue(sourceFile) },
        )
    }
}

/**
 * Loads and validates all declarative curated genealogy JSON packs under `resources/genealogy/`.
 * The pack index `genealogy/packs.json` is generated at build time by Gradle from JSON files in `src/main/resources/genealogy/`.
 * Adding a new family pack is a single JSON file addition plus tests — no Kotlin verifier or Bridge edits needed.
 */
object CuratedGenealogyRegistry {
    private const val INDEX_PATH = "genealogy/packs.json"

    val ALL_PACKS: List<CuratedGenealogyCatalogue> by lazy { loadAll() }

    fun loadAll(): List<CuratedGenealogyCatalogue> {
        val loader = CuratedGenealogyRegistry::class.java.classLoader
        val indexText = loader.getResourceAsStream(INDEX_PATH)?.bufferedReader()?.use { it.readText() }
            ?: error("Missing generated curated genealogy index resource: $INDEX_PATH")
        val packFiles = ContractJson.decodeFromString<List<String>>(indexText)
        val packs = packFiles.map { fileName ->
            val path = "genealogy/$fileName"
            val text = loader.getResourceAsStream(path)?.bufferedReader()?.use { it.readText() }
                ?: error("Missing curated genealogy pack resource: $path")
            try {
                ContractJson.decodeFromString<CuratedGenealogyPackDto>(text).toCatalogue(fileName)
            } catch (ex: Exception) {
                throw IllegalArgumentException("Invalid curated genealogy pack $fileName: ${ex.message}", ex)
            }
        }
        // Guard against duplicate family IDs, duplicate versions, or colliding placeholder IDs across packs.
        val seenIds = hashSetOf<String>()
        val seenVersions = hashSetOf<String>()
        val seenPlaceholders = hashSetOf<String>()
        for (pack in packs) {
            require(seenIds.add(pack.id)) { "Duplicate curated genealogy pack id: ${pack.id}" }
            require(seenVersions.add(pack.version)) { "Duplicate curated genealogy version: ${pack.version}" }
            for (legacy in pack.legacyVariants) {
                require(legacy.id == pack.id) {
                    "Legacy variant ${legacy.version} must share family id ${pack.id}, got ${legacy.id}"
                }
                require(seenVersions.add(legacy.version)) {
                    "Duplicate curated genealogy version: ${legacy.version}"
                }
            }
            val packPlaceholders = pack.links.flatMap { listOf(it.child, it.parent) }
                .filterIsInstance<GenealogyNode.Anonymous>()
                .map { it.id }
                .toSet()
            for (ph in packPlaceholders) {
                require(seenPlaceholders.add(ph)) { "Placeholder ID $ph collides across curated genealogy packs" }
            }
        }
        return packs
    }
}
