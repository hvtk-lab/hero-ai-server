package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.ParentalRole
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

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
            require(id.removePrefix(CuratedGenealogyCatalogue.PLACEHOLDER_PREFIX).isNotBlank()) {
                "Anonymous node ID must have a non-blank name after placeholder: prefix"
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
) {
    init {
        validate()
    }

    /** Validates required declarations, collisions, self-loops, cycles, conflicting parentage, and unused nodes. */
    fun validate(knownRealHeroIds: Set<String> = emptySet(), sourceFile: String? = null) {
        val label = if (sourceFile != null) "$sourceFile ($version)" else version
        require(id.isNotBlank()) { "Curated genealogy $label must declare a non-blank id" }
        require(version.isNotBlank()) { "Curated genealogy $label must declare a non-blank version" }
        require(familyName.isNotBlank()) { "Curated genealogy $label must declare a non-blank familyName" }
        require(clanId.isNotBlank() && !isPlaceholderId(clanId)) {
            "Curated genealogy $label must declare a valid non-placeholder clanId"
        }
        require(anchorHeroIds.isNotEmpty()) {
            "Curated genealogy $label must declare at least one hero in anchors"
        }
        for (anchorId in anchorHeroIds) {
            require(anchorId.isNotBlank() && !isPlaceholderId(anchorId)) {
                "Curated genealogy $label declares invalid anchorHeroId: '$anchorId'"
            }
        }

        val nativeIds = anchorHeroIds + knownRealHeroIds
        val anonymousNodes = linkedSetOf<String>()
        val fathersByChild = linkedMapOf<String, MutableSet<String>>()
        val mothersByChild = linkedMapOf<String, MutableSet<String>>()
        val parentsByChild = linkedMapOf<String, MutableSet<String>>()
        val undirectedAdj = linkedMapOf<String, MutableSet<String>>()
        val realNodesInLinks = linkedSetOf<String>()
        val seenLinks = linkedSetOf<Triple<String, String, ParentalRole>>()

        for (link in links) {
            require(link.child.id != link.parent.id) {
                "Curated genealogy $label has self-loop on ${link.child.id}"
            }
            require(seenLinks.add(Triple(link.child.id, link.parent.id, link.parentalRole))) {
                "Curated genealogy $label has duplicate link ${link.child.id} -> ${link.parent.id} (${link.parentalRole})"
            }
            for (node in listOf(link.child, link.parent)) {
                when (node) {
                    is GenealogyNode.Anonymous -> {
                        require(node.id !in nativeIds) {
                            "Curated genealogy $label placeholder ${node.id} collides with native hero ID"
                        }
                        anonymousNodes += node.id
                    }
                    is GenealogyNode.NativeHero -> {
                        require(node.id in anchorHeroIds) {
                            "Curated genealogy $label link references undeclared anchorHeroId: ${node.id}"
                        }
                        realNodesInLinks += node.id
                    }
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

        val requiredFatherByChild = linkedMapOf<String, String>()
        for ((child, father) in requiredFatherLinks) {
            require(child.isNotBlank() && !isPlaceholderId(child) && child in anchorHeroIds) {
                "Curated genealogy $label requiredFatherLinks child is not a declared anchorHeroId: '$child'"
            }
            require(father.isNotBlank() && !isPlaceholderId(father) && father in anchorHeroIds) {
                "Curated genealogy $label requiredFatherLinks father is not a declared anchorHeroId: '$father'"
            }
            require(child != father) {
                "Curated genealogy $label requiredFatherLinks has self-link on $child"
            }
            val prior = requiredFatherByChild.put(child, father)
            require(prior == null || prior == father) {
                "Curated genealogy $label requiredFatherLinks assigns conflicting fathers to $child: $prior, $father"
            }
            val curatedFathers = fathersByChild[child].orEmpty()
            require(curatedFathers.all { it == father }) {
                "Curated genealogy $label requiredFatherLinks for $child conflicts with curated father links: $curatedFathers"
            }
        }

        for (noFatherAnchor in noFatherAnchors) {
            require(noFatherAnchor.isNotBlank() && !isPlaceholderId(noFatherAnchor) && noFatherAnchor in anchorHeroIds) {
                "Curated genealogy $label noFatherAnchors references undeclared anchorHeroId: '$noFatherAnchor'"
            }
            require(noFatherAnchor !in requiredFatherByChild) {
                "Curated genealogy $label lists $noFatherAnchor in both noFatherAnchors and requiredFatherLinks"
            }
        }

        for ((sibA, sibB) in requiredSiblingPairs) {
            require(sibA.isNotBlank() && !isPlaceholderId(sibA) && sibA in anchorHeroIds) {
                "Curated genealogy $label requiredSiblingPairs references undeclared anchorHeroId: '$sibA'"
            }
            require(sibB.isNotBlank() && !isPlaceholderId(sibB) && sibB in anchorHeroIds) {
                "Curated genealogy $label requiredSiblingPairs references undeclared anchorHeroId: '$sibB'"
            }
            require(sibA != sibB) {
                "Curated genealogy $label requiredSiblingPairs has self-link on $sibA"
            }
        }

        for ((child, fathers) in fathersByChild) {
            require(fathers.size <= 1) {
                "Curated genealogy $label assigns multiple fathers to $child: $fathers"
            }
        }
        for ((child, mothers) in mothersByChild) {
            require(mothers.size <= 1) {
                "Curated genealogy $label assigns multiple mothers to $child: $mothers"
            }
        }
        for ((child, parents) in parentsByChild) {
            require(parents.size <= 2) {
                "Curated genealogy $label assigns more than two parents to $child: $parents"
            }
            val fatherSet = fathersByChild[child].orEmpty()
            val motherSet = mothersByChild[child].orEmpty()
            require((fatherSet intersect motherSet).isEmpty()) {
                "Curated genealogy $label assigns dual parental role for $child"
            }
        }

        // Cycle check on child -> parent directed edges.
        val state = hashMapOf<String, Int>() // 0 = unvisited, 1 = visiting, 2 = done
        fun dfsCycle(node: String) {
            state[node] = 1
            for (parent in parentsByChild[node].orEmpty()) {
                when (state[parent] ?: 0) {
                    1 -> throw IllegalArgumentException("Curated genealogy $label contains cycle through $node -> $parent")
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
                "Curated genealogy $label has unnecessary anonymous node $anonId (degree=$degree)"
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
                "Curated genealogy $label anonymous node $anonId does not connect at least two real heroes"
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
    val anchors: Map<String, String>,
    val requiredFatherLinks: List<CuratedFatherRequirementDto> = emptyList(),
    val requiredSiblingPairs: List<List<String>> = emptyList(),
    val noFatherAnchors: List<String> = emptyList(),
    val curatedLinks: List<CuratedLinkDto>,
    val sourceCitations: List<String>,
    val reviewNotes: String,
) {
    fun toCatalogue(sourceFile: String): CuratedGenealogyCatalogue {
        fun nodeOf(id: String): GenealogyNode =
            if (CuratedGenealogyCatalogue.isPlaceholderId(id)) GenealogyNode.Anonymous(id)
            else GenealogyNode.NativeHero(id)

        require(id.isNotBlank()) { "Curated genealogy pack $sourceFile has blank id" }
        // English names document the pack. Only native IDs participate in verification.
        for ((heroId, name) in anchors) {
            require(name.isNotBlank()) { "Blank English name for anchor $heroId in $sourceFile" }
        }
        val catalogue = CuratedGenealogyCatalogue(
            id = id,
            version = version,
            familyName = familyName,
            clanId = clanId,
            anchorHeroIds = anchors.keys,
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
        )
        // Re-validate with the source filename so diagnostics point directly to the offending pack resource.
        catalogue.validate(sourceFile = sourceFile)
        return catalogue
    }
}

/**
 * Loads and validates all declarative curated genealogy JSON packs under `resources/genealogy/`.
 * The pack index `genealogy/packs.json` is generated at build time by Gradle from JSON files in
 * `src/main/resources/genealogy/`. Adding a new family pack is a single JSON file addition — no Kotlin
 * verifier, tracked index, Bridge, or Contract edits needed.
 */
object CuratedGenealogyRegistry {
    const val INDEX_PATH = "genealogy/packs.json"

    // Strict local decoder so obsolete or typo fields (such as legacyVariants) fail fast with resource and key name.
    private val PackJson: Json = Json {
        ignoreUnknownKeys = false
    }

    val ALL_PACKS: List<CuratedGenealogyCatalogue> by lazy { loadAll() }

    /** Returns true only when [heroA] and [heroB] are both declared anchors in the same curated pack. */
    fun sharesPack(
        heroA: String,
        heroB: String,
        packs: List<CuratedGenealogyCatalogue> = ALL_PACKS,
    ): Boolean = packs.any { heroA in it.anchorHeroIds && heroB in it.anchorHeroIds }

    /** Returns the sorted pack filenames recorded in the generated `genealogy/packs.json` index. */
    fun loadPackFileNames(): List<String> {
        val loader = CuratedGenealogyRegistry::class.java.classLoader
        val indexText = loader.getResourceAsStream(INDEX_PATH)?.bufferedReader()?.use { it.readText() }
            ?: error("Missing generated curated genealogy index resource: $INDEX_PATH")
        return decodePackFileNames(indexText)
    }

    fun loadAll(): List<CuratedGenealogyCatalogue> {
        val loader = CuratedGenealogyRegistry::class.java.classLoader
        val indexText = loader.getResourceAsStream(INDEX_PATH)?.bufferedReader()?.use { it.readText() }
            ?: error("Missing generated curated genealogy index resource: $INDEX_PATH")
        return loadFrom(indexText) { fileName ->
            val path = "genealogy/$fileName"
            loader.getResourceAsStream(path)?.bufferedReader()?.use { it.readText() }
                ?: error("Missing curated genealogy pack resource: $path")
        }
    }

    internal fun decodePackFileNames(indexText: String): List<String> {
        val packFiles = PackJson.decodeFromString<List<String>>(indexText)
        require(packFiles.size == packFiles.toSet().size) {
            "Duplicate filenames in curated genealogy index: $packFiles"
        }
        require(packFiles == packFiles.sorted()) {
            "Curated genealogy index is not sorted: $packFiles"
        }
        return packFiles
    }

    internal fun loadFrom(
        indexText: String,
        readPack: (String) -> String,
    ): List<CuratedGenealogyCatalogue> {
        val packFiles = decodePackFileNames(indexText)
        val packs = packFiles.map { fileName -> decodePack(fileName, readPack(fileName)) }
        validatePacks(packs)
        return packs
    }

    internal fun decodePack(fileName: String, jsonText: String): CuratedGenealogyCatalogue = try {
        PackJson.decodeFromString<CuratedGenealogyPackDto>(jsonText).toCatalogue(fileName)
    } catch (ex: Exception) {
        throw IllegalArgumentException("Invalid curated genealogy pack $fileName: ${ex.message}", ex)
    }

    internal fun validatePacks(packs: List<CuratedGenealogyCatalogue>) {
        // Guard against duplicate family IDs, duplicate versions, or colliding placeholder IDs across packs.
        val seenIds = hashSetOf<String>()
        val seenVersions = hashSetOf<String>()
        val seenPlaceholders = hashSetOf<String>()
        for (pack in packs) {
            require(seenIds.add(pack.id)) { "Duplicate curated genealogy pack id: ${pack.id}" }
            require(seenVersions.add(pack.version)) { "Duplicate curated genealogy version: ${pack.version}" }
            val packPlaceholders = pack.links.flatMap { listOf(it.child, it.parent) }
                .filterIsInstance<GenealogyNode.Anonymous>()
                .map { it.id }
                .toSet()
            for (ph in packPlaceholders) {
                require(seenPlaceholders.add(ph)) { "Placeholder ID $ph collides across curated genealogy packs" }
            }
        }
    }
}
