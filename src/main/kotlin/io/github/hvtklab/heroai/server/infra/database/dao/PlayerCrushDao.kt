package io.github.hvtklab.heroai.server.infra.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import io.github.hvtklab.heroai.server.infra.database.entity.PlayerCrushEntity

@Dao
interface PlayerCrushDao {
    @Upsert
    suspend fun upsert(crush: PlayerCrushEntity)

    @Query("DELETE FROM player_crushes WHERE campaign_key = :campaignKey AND hero_id = :heroId")
    suspend fun delete(campaignKey: String, heroId: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM player_crushes WHERE campaign_key = :campaignKey AND hero_id = :heroId)")
    suspend fun isCrush(campaignKey: String, heroId: String): Boolean

    @Query("SELECT hero_id FROM player_crushes WHERE campaign_key = :campaignKey ORDER BY created_at_epoch_ms ASC, hero_id ASC")
    suspend fun findHeroIdsByCampaign(campaignKey: String): List<String>
}
