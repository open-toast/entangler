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

private const val INSTANTIATING = "writeSmallInt 0"
private const val OPAQUE = "writeSmallInt 1"
private const val ONE_RULE = "writeSmallInt 1"
private const val NO_RULES = "writeSmallInt 0"

private fun written(loader: DaemonLoader, chain: String, caching: () -> Boolean): List<String> {
    val rule = chainRule(loader, chain, Runnable::class.java)
    val lists = loader.type("com.google.common.collect.ImmutableList")
    val rules = lists.static("copyOf", listOf(rule))
    val none = lists.static("copyOf", emptyList<Any>())
    val compatibility = chain == COMPATIBILITY_CHAIN
    val strategy =
        loader
            .type("org.gradle.api.internal.attributes.immutable.ImmutableAttributesSchema\$ImmutableAttributeMatchingStrategy")
            .constructors
            .single()
            .newInstance(if (compatibility) rules else none, if (compatibility) none else rules)
    val parameters = loader.fake("org.gradle.internal.buildtree.BuildModelParameters") { _, _ -> caching() }
    val owner = loader.fake("org.gradle.internal.serialize.graph.IsolateOwner") { _, _ -> parameters }
    val isolate = loader.fake("org.gradle.internal.serialize.graph.WriteIsolate") { _, _ -> owner }
    val unit = loader.type("kotlin.Unit").getField("INSTANCE").get(null)
    val calls = mutableListOf<String>()
    val context =
        loader.fake("org.gradle.internal.serialize.graph.WriteContext") { name, arguments ->
            when (name) {
                "getIsolate" -> {
                    isolate
                }

                "write" -> {
                    calls += if (arguments.first() === rule) "write the rule" else "write its parameters"
                    unit
                }

                "writeClass" -> {
                    calls += "writeClass ${(arguments.single() as Class<*>).name}"
                }

                else -> {
                    calls += "$name ${arguments.single()}"
                }
            }
        }
    val empty = loader.type("kotlin.coroutines.EmptyCoroutineContext").getField("INSTANCE").get(null)
    val continuation = loader.fake("kotlin.coroutines.Continuation") { _, _ -> empty }
    val codec = loader.type(SCHEMA_CODEC)
    val result = codec.static("access\$writeStrategy", context, strategy, continuation)
    assertThat(result).isSameInstanceAs(unit)
    return if (compatibility) calls.dropLast(1) else calls.drop(1)
}

class SchemaCodecRewriteTest {
    @ParameterizedTest
    @ValueSource(strings = [COMPATIBILITY_CHAIN, DISAMBIGUATION_CHAIN])
    fun `per-project model caching serializes chain rules as their rule class and parameters`(chain: String) {
        assertThat(written(patched, chain) { true })
            .containsExactly(ONE_RULE, INSTANTIATING, "writeClass java.lang.Runnable", "write its parameters")
            .inOrder()
    }

    @ParameterizedTest
    @ValueSource(strings = [COMPATIBILITY_CHAIN, DISAMBIGUATION_CHAIN])
    fun `uses Gradle's default chain rule encoding without per-project model caching`(chain: String) {
        val shipped = written(stock, chain) { error("Gradle as shipped does not ask") }

        assertThat(shipped).containsExactly(ONE_RULE, OPAQUE, "write the rule").inOrder()
        assertThat(written(patched, chain) { false }).isEqualTo(shipped)
    }

    @Test
    fun `uses Gradle's default chain rule encoding when model parameters are unreadable`() {
        assertThat(written(patched, COMPATIBILITY_CHAIN) { error("no such service") })
            .containsExactly(ONE_RULE, OPAQUE, "write the rule")
            .inOrder()
    }

    @Test
    fun `writes two empty lists for a strategy with no rules`() {
        val lists = patched.type("com.google.common.collect.ImmutableList")
        val none = lists.static("copyOf", emptyList<Any>())
        val calls = mutableListOf<String>()
        val context =
            patched.fake("org.gradle.internal.serialize.graph.WriteContext") { name, arguments ->
                calls.add("$name ${arguments.single()}")
            }
        val empty = patched.type("kotlin.coroutines.EmptyCoroutineContext").getField("INSTANCE").get(null)
        val strategy =
            patched
                .type("org.gradle.api.internal.attributes.immutable.ImmutableAttributesSchema\$ImmutableAttributeMatchingStrategy")
                .constructors
                .single()
                .newInstance(none, none)

        patched.type(SCHEMA_CODEC).static(
            "access\$writeStrategy",
            context,
            strategy,
            patched.fake("kotlin.coroutines.Continuation") { _, _ ->
                empty
            }
        )

        assertThat(calls).containsExactly(NO_RULES, NO_RULES).inOrder()
    }
}
