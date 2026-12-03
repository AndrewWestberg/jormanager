package com.swiftmako.jormanager.controllers.utils

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.model.StakeAddressInfo
import com.swiftmako.jormanager.spring.config.Configuration
import org.junit.jupiter.api.Test
import tools.jackson.core.type.TypeReference

class StakeAddressInfoTest {
    @Test
    fun testStakeAddressInfo() {
        val json =
            """
            |[
            |    {
            |        "address": "stake1uyenhm5yptcaf4j4dkyel9epvr94g7h36dts6599t84ma0g2msety",
            |        "delegation": null,
            |        "rewardAccountBalance": 0
            |    }
            |]
            """.trimMargin()
        val stakeAddressInfos =
            Configuration()
                .getJsonMapper()
                .readValue(json, object : TypeReference<List<StakeAddressInfo>>() {})

        assertThat(stakeAddressInfos.size).isEqualTo(1)
    }
}
