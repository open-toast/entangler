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

package com.toasttab.entangler.analyzer.detekt.tool

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.net.URLClassLoader

private class Closing : URLClassLoader(emptyArray()) {
    var closed = false

    override fun close() {
        closed = true
        super.close()
    }
}

class PluginLoadersTest {
    private val loaders = PluginLoaders()
    private val made = mutableListOf<Closing>()

    private fun held(name: String): PluginLoader =
        loaders.shared(name) { Closing().also { made += it } }

    @Test
    fun `shares a loader per name and closes it when the last caller releases it`() {
        val first = held("rules")
        val second = held("rules")
        val other = held("other rules")

        loaders.forget(first)
        val open = made.map { it.closed }
        loaders.forget(second)

        assertThat(second.loader).isSameInstanceAs(first.loader)
        assertThat(other.loader).isNotSameInstanceAs(first.loader)
        assertThat(open).containsExactly(false, false).inOrder()
        assertThat(made.map { it.closed }).containsExactly(true, false).inOrder()
    }

    @Test
    fun `creates a new loader for the same name after the old one closes`() {
        val first = held("rules")
        loaders.forget(first)
        loaders.forget(null)

        val next = held("rules")

        assertThat(next.loader).isNotSameInstanceAs(first.loader)
        assertThat(made.map { it.closed }).containsExactly(true, false).inOrder()
    }

    @Test
    fun `separate PluginLoaders instances use different loaders for the same name`() {
        val first = held("rules")

        val apart = PluginLoaders().shared("rules") { Closing().also { made += it } }

        assertThat(apart.loader).isNotSameInstanceAs(first.loader)
    }
}
