package io.github.hvtklab.heroai.server.domain.memory

import io.github.hvtklab.heroai.contract.social.journal.ReasonCode
import io.github.hvtklab.heroai.contract.social.journal.SocialReasonDto

internal fun journalDetail(code: String, value: Any): SocialReasonDto =
    SocialReasonDto(ReasonCode(code), mapOf("value" to value.toString()))
