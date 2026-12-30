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
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

private const val UNRELATED = "org/gradle/api/Action"

private val patches = knownGradle.getValue(gradleVersion)

class GradleTransformerTest {
    @TempDir
    lateinit var directory: Path

    private val file: Path
        get() = directory.resolve("record")

    private fun transformer(patches: Map<String, Patch>): GradleTransformer =
        GradleTransformer(patches, Record(file.toString(), 7))

    private fun recorded(): List<String> =
        if (Files.exists(file)) Files.readAllLines(file) else emptyList()

    @Test
    fun `the agent supports the Gradle version running this build`() {
        assertThat(knownGradle).containsKey(gradleVersion)
    }

    @Test
    fun `the agent jar lists its revision and supported Gradle versions for clients`() {
        val listed = Agent::class.java.getResourceAsStream("versions")!!.use { it.reader().readLines() }
        val revision = Agent::class.java.getResourceAsStream("revision")!!.use { it.reader().readLines() }

        assertThat(listed).containsExactlyElementsIn(knownGradle.keys)
        assertThat(revision).containsExactly(REVISION)
    }

    @Test
    fun `rewrites, links and records every supported class`() {
        val transformer = transformer(patches)

        patches.keys.forEach { name ->
            val shipped = stock.shipped(name)

            assertThat(transformer.transform(null, name, null, null, shipped)).isNotEqualTo(shipped)
            assertThat(patched.type(name).classLoader).isSameInstanceAs(patched)
        }
        assertThat(recorded()).containsExactlyElementsIn(patches.keys.map { "7 changed $it" })
    }

    @Test
    fun `skips unknown classes without recording them`() {
        assertThat(transformer(patches).transform(null, UNRELATED, null, null, stock.shipped(UNRELATED))).isNull()
        assertThat(transformer(patches).transform(null, null, null, null, stock.shipped(UNRELATED))).isNull()
        assertThat(transformer(patches).transform(null, "$COMPATIBILITY_CHAIN\$ValidatingAction", null, null, stock.shipped(UNRELATED))).isNull()
        assertThat(recorded()).isEmpty()
    }

    @Test
    fun `skips a known class with unexpected bytes and records both hashes`() {
        val other = stock.shipped(UNRELATED)

        patches.forEach { (name, patch) ->
            assertThat(transformer(patches).transform(null, name, null, null, other)).isNull()
            assertThat(recorded().last()).isEqualTo("7 unchanged $name: its bytes are ${sha256(other)}, not the known ${patch.sha256}")
        }
    }

    @Test
    fun `records and skips a class when the rewrite finds no match`() {
        val shipped = stock.shipped(COMPATIBILITY_CHAIN)
        val misplaced =
            mapOf(
                COMPATIBILITY_CHAIN to Patch("any", sha256(shipped), ::SchemaCodecRewrite),
                DISAMBIGUATION_CHAIN to Patch("any", sha256(shipped), ::ComponentProviderRewrite)
            )

        assertThat(transformer(misplaced).transform(null, COMPATIBILITY_CHAIN, null, null, shipped)).isNull()
        assertThat(transformer(misplaced).transform(null, DISAMBIGUATION_CHAIN, null, null, shipped)).isNull()
        assertThat(recorded())
            .containsExactly(
                "7 unchanged $COMPATIBILITY_CHAIN: java.lang.IllegalStateException: writeStrategy takes rules from 0 places, not 2",
                "7 unchanged $DISAMBIGUATION_CHAIN: java.lang.IllegalStateException: createLocalComponentState returns from 0 places, not 1",
            )
            .inOrder()
    }

    @Test
    fun `records and skips invalid class bytes`() {
        val garbage = byteArrayOf(1, 2, 3)
        val patch = mapOf(UNRELATED to Patch("any", sha256(garbage)) { it })

        assertThat(transformer(patch).transform(null, UNRELATED, null, null, garbage)).isNull()
        assertThat(recorded().single()).startsWith("7 unchanged $UNRELATED: java.lang.")
    }

    @Test
    fun `a daemon without the agent has no added methods`() {
        val added =
            patches.keys.flatMap { name ->
                stock
                    .type(name)
                    .declaredMethods
                    .map { it.name }
                    .filter { it.startsWith("entangler") }
            }

        assertThat(added).isEmpty()
    }
}
