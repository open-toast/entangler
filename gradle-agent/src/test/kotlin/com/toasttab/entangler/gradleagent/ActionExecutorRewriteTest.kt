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
import java.util.function.Supplier

private const val PAYLOAD = "org.gradle.tooling.internal.provider.serialization.SerializedPayload"

private fun payload(loader: DaemonLoader, header: Any?, vararg chunks: String): Any =
    loader
        .type(PAYLOAD)
        .constructors
        .single()
        .newInstance(header, chunks.map { it.toByteArray() })

class ActionExecutorRewriteTest {
    private val executor = patched.type(ACTION_EXECUTOR)

    private fun hashed(loader: DaemonLoader, payload: Any?): Any? {
        val asked = mutableListOf<Any?>()
        val nothing = loader.fake("org.gradle.internal.snapshot.ValueSnapshot") { _, _ -> null }
        val snapshotter =
            loader.fake("org.gradle.internal.snapshot.ValueSnapshotter") { _, arguments ->
                asked += arguments.first()
                nothing
            }
        val constructor = loader.type(ACTION_EXECUTOR).constructors.single()
        val arguments = constructor.parameterTypes.map { if (it.name.endsWith(".ValueSnapshotter")) snapshotter else null }
        val made = constructor.newInstance(*arguments.toTypedArray())
        val provider = made.javaClass.declaredMethods.single { it.name == "payloadHashProvider" }.also { it.isAccessible = true }
        (provider.invoke(made, payload) as Supplier<*>).get()
        return asked.single()
    }

    @Test
    fun `keys client actions containing the token by payload regardless of client class loaders`() {
        val one = payload(patched, "the class loaders of one process", "an action with $TOKEN and more", "its second part")
        val other = payload(patched, "the class loaders of another process", "an action with $TOKEN and more", "its second part")
        val changed = payload(patched, "the class loaders of one process", "an action with $TOKEN and less", "its second part")
        val split = payload(patched, "the class loaders of one process", "an action with $TOKEN and more", "its second", " part")

        val key = executor.static(STABLE, one)

        assertThat(key as String).startsWith("$TOKEN ")
        assertThat(key).hasLength(TOKEN.length + 65)
        assertThat(executor.static(STABLE, other)).isEqualTo(key)
        assertThat(executor.static(STABLE, changed)).isNotEqualTo(key)
        assertThat(executor.static(STABLE, split)).isNotEqualTo(key)
        assertThat(hashed(patched, one)).isEqualTo(key)
    }

    @Test
    fun `uses Gradle's key unless a client action contains the token`() {
        val plain = payload(patched, "the class loaders", "an action without the token")
        val model = "a model's name"

        assertThat(executor.static(STABLE, plain)).isSameInstanceAs(plain)
        assertThat(executor.static(STABLE, model)).isSameInstanceAs(model)
        assertThat(executor.static(STABLE, null)).isNull()
        assertThat(hashed(patched, plain)).isSameInstanceAs(plain)
        assertThat(hashed(patched, model)).isSameInstanceAs(model)
    }

    @Test
    fun `without the agent the executor hashes the payload itself`() {
        val marked = payload(stock, "the class loaders", "an action with $TOKEN")

        assertThat(hashed(stock, marked)).isSameInstanceAs(marked)
    }

    @Test
    fun `uses Gradle's key for unreadable payloads`() {
        val odd = payload(patched, null)
        val chunks = odd.javaClass.getDeclaredField("serializedModel").also { it.isAccessible = true }
        chunks.set(odd, listOf("not bytes", TOKEN.toByteArray()))

        assertThat(StableKey.of(odd)).isSameInstanceAs(odd)
        assertThat(executor.static(STABLE, odd)).isSameInstanceAs(odd)
    }
}
