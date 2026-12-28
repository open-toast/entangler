package com.toasttab.entangler.analyzer.detekt.settings

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.tool.CONTRACT
import com.toasttab.entangler.analyzer.api.tool.foreign
import com.toasttab.entangler.analyzer.api.tool.reachable
import org.junit.jupiter.api.Test

private val SHARED = setOf(CONTRACT, DetektSettings::class.java.packageName)

class DetektSettingsTest {
    @Test
    fun `detekt settings use only JDK, contract and detekt settings types`() {
        assertThat(foreign(reachable(listOf(DetektSettings::class.java), SHARED), SHARED)).isEmpty()
    }
}
