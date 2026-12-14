package io.github.hvtklab.heroai.server.domain.social.model

enum class OfficerTrack(
    val branch: OfficerBranch,
) {
    VANGUARD(OfficerBranch.MARTIAL),
    COMMANDER(OfficerBranch.MARTIAL),
    DEFENDER(OfficerBranch.MARTIAL),
    ADMINISTRATOR(OfficerBranch.CIVIL),
    DIPLOMAT(OfficerBranch.CIVIL),
    STRATEGIST(OfficerBranch.CIVIL),
    ;

    fun isComplementaryTo(other: OfficerTrack): Boolean = when (this) {
        VANGUARD -> other == STRATEGIST
        COMMANDER -> other == DIPLOMAT
        DEFENDER -> other == ADMINISTRATOR
        ADMINISTRATOR -> other == DEFENDER
        DIPLOMAT -> other == COMMANDER
        STRATEGIST -> other == VANGUARD
    }
}
