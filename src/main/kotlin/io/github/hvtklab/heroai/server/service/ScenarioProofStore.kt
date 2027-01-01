package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import java.util.concurrent.atomic.AtomicReference

/** Runtime proof for the active campaign. Writers publish and reset it at the commit boundary. */
class ScenarioProofStore {
    internal data class Observation(
        val campaignKey: String,
        val sessionEpoch: Long?,
        val gameDay: Int,
        val profile: NativeScenarioProfileSnapshot?,
    )

    private val committed = AtomicReference<Observation?>()

    internal fun publish(observation: Observation) {
        committed.set(observation.takeIf { it.profile != null })
    }

    internal fun clear() {
        committed.set(null)
    }

    internal fun forCampaign(campaignKey: String): Observation? =
        committed.get()?.takeIf { it.campaignKey == campaignKey }

    internal fun profileFor(campaignKey: String, epoch: Long?, cutoffDay: Int): NativeScenarioProfileSnapshot? =
        forCampaign(campaignKey)?.takeIf { it.sessionEpoch == epoch && it.gameDay <= cutoffDay }?.profile
}
