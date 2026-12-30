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

package com.toasttab.entangler.gradleagent

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class RuleChainRewriteTest {
    @ParameterizedTest
    @ValueSource(strings = [COMPATIBILITY_CHAIN, DISAMBIGUATION_CHAIN])
    fun `a chain rule unwraps to the action that instantiates its rule class`(chain: String) {
        val rule = chainRule(patched, chain, Runnable::class.java)

        val unwrapped = patched.type(chain).static(UNWRAPPED, rule)!!

        assertThat(rule.javaClass.name).endsWith("RuleChain\$ValidatingAction")
        assertThat(unwrapped.javaClass.name).isEqualTo("org.gradle.internal.action.InstantiatingAction")
        assertThat(ruleClassOf(unwrapped)).isEqualTo(Runnable::class.java)
    }

    @ParameterizedTest
    @ValueSource(strings = [COMPATIBILITY_CHAIN, DISAMBIGUATION_CHAIN])
    fun `objects created outside a chain unwrap to themselves`(chain: String) {
        val other = Any()

        assertThat(patched.type(chain).static(UNWRAPPED, other)).isSameInstanceAs(other)
        assertThat(patched.type(chain).static(UNWRAPPED, null)).isNull()
    }

    @Test
    fun `neither chain unwraps the other's rules`() {
        val rule = chainRule(patched, DISAMBIGUATION_CHAIN, Runnable::class.java)

        assertThat(patched.type(COMPATIBILITY_CHAIN).static(UNWRAPPED, rule)).isSameInstanceAs(rule)
    }

    @Test
    fun `chain rules for the same rule class remain equal`() {
        val rule = chainRule(patched, COMPATIBILITY_CHAIN, Runnable::class.java)

        assertThat(rule).isEqualTo(chainRule(patched, COMPATIBILITY_CHAIN, Runnable::class.java))
        assertThat(rule).isNotEqualTo(chainRule(patched, COMPATIBILITY_CHAIN, Comparable::class.java))
    }
}
