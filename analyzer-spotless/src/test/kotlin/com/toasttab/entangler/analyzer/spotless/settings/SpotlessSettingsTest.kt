package com.toasttab.entangler.analyzer.spotless.settings

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.tool.CONTRACT
import com.toasttab.entangler.analyzer.api.tool.foreign
import com.toasttab.entangler.analyzer.api.tool.reachable
import org.junit.jupiter.api.Test

private val SHARED = setOf(CONTRACT, SpotlessSettings::class.java.packageName)

class SpotlessSettingsTest {
    @Test
    fun `Spotless settings use only JDK, contract and Spotless settings types`() {
        assertThat(foreign(reachable(listOf(SpotlessSettings::class.java), SHARED), SHARED)).isEmpty()
    }
}
