/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler.rules

import com.google.common.truth.Truth.assertThat
import dev.detekt.api.RuleSetProvider
import org.junit.jupiter.api.Test
import java.util.ServiceLoader

class EntanglerRulesTest {
    @Test
    fun `detekt finds the rule set and each of its rules by name`() {
        val provider = ServiceLoader.load(RuleSetProvider::class.java).single { it is EntanglerRules }

        assertThat(provider.ruleSetId.value).isEqualTo("entangler")
        assertThat(provider.instance().rules.keys.map { it.value })
            .containsExactly(
                "NoBracelessIf",
                "NoRawJson",
                "NoByteArrayInDataClass",
                "NoCompanionInTest",
                "NoEmDash",
                "NoDefaultOnInjected",
                "NoCamelCaseTestName"
            )
    }
}
