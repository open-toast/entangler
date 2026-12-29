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

package com.toasttab.entangler.analyzer.api

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy

private val NOTHING_REPORTED = Reported(emptyList(), emptyMap())

private inline fun <reified T> unasked(): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> error("${method.name} was asked") } as T

private object Bare : AnalyzerProvider {
    override fun analyzers(host: Host): List<Analyzer> =
        emptyList()
}

class DefaultsTest {
    @Test
    fun `providers read no sections by default`() {
        assertThat(Bare.sections).isEmpty()
        assertThat(Bare.analyzers(unasked())).isEmpty()
    }

    @Test
    fun `full task coverage leaves nothing unread and no tooling means no artifacts or versions`() {
        assertThat(StandIn.Whole.unread(NOTHING_REPORTED)).isSameInstanceAs(Unread.NOTHING)
        assertThat(Tooling.None.artifacts(NOTHING_REPORTED)).isEmpty()
        assertThat(Tooling.None.versions(NOTHING_REPORTED)).isEmpty()
    }

    @Test
    fun `a tool outcome prints as its name`() {
        assertThat(listOf(ToolOutcome.TOLD, ToolOutcome.UNSURE, ToolOutcome.UNABLE).map { it.toString() })
            .containsExactly("TOLD", "UNSURE", "UNABLE")
            .inOrder()
    }
}
