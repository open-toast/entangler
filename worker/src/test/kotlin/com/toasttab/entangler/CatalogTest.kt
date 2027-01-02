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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.catalogReferences
import com.toasttab.entangler.workspace.catalogVersions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.tomlj.Toml
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import kotlin.io.path.writeText

private fun catalog(directory: Path, text: String): Path =
    directory.resolve("catalog.toml").also { it.writeText(text) }

class CatalogTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `reads only the versions table`() {
        val versions =
            catalogVersions(
                catalog(
                    temporary,
                    """
                    [versions]
                    detekt = "2.0.0-alpha.8"
                    android-lint = "32.5.1" # follows the Android Gradle plugin
                    guava = { strictly = "33.3.0-jre" }
                    kotlin = { require = "2.5.0", prefer = "2.5.20" }

                    [libraries]
                    detekt-cli = { module = "dev.detekt:detekt-cli", version.ref = "detekt" }
                    plain = "com.example:plain:1.0"

                    [plugins]
                    kotlin = { id = "org.jetbrains.kotlin.jvm", version = "2.5.0" }
                    """.trimIndent(),
                )
            )

        assertThat(versions).containsExactlyEntriesIn(
            mapOf(
                "detekt" to "2.0.0-alpha.8",
                "android-lint" to "32.5.1",
                "guava" to "33.3.0-jre",
                "kotlin" to "2.5.0"
            )
        )
    }

    @Test
    fun `reads version keys for a group's libraries and a plugin`() {
        val references =
            catalogReferences(
                Toml.parse(
                    catalog(
                        temporary,
                        """
                    [versions]
                    ktlint = "1.8.0"
                    monitor = "1.8.0"

                    [libraries]
                    ktlint-engine = { module = "com.pinterest.ktlint:ktlint-rule-engine", version.ref = "ktlint" }
                    ktlint-rules = { group = "com.pinterest.ktlint", name = "ktlint-ruleset-standard", version.ref = "ktlint" }
                    monitor = { module = "androidx.test:monitor", version.ref = "monitor" }
                    plain = "com.example:plain:1.0"
                    pinned = { module = "com.example:pinned", version = "2.0" }

                    [plugins]
                    detekt = { id = "dev.detekt", version.ref = "detekt" }
                        """.trimIndent(),
                    )
                )
            )

        assertThat(references).containsExactlyEntriesIn(
            mapOf(
                "com.pinterest.ktlint" to setOf("ktlint"),
                "androidx.test" to setOf("monitor"),
                "dev.detekt" to setOf("detekt")
            )
        )
    }

    @Test
    fun `returns no versions when the catalog has no versions table`() {
        assertThat(catalogVersions(catalog(temporary, "[libraries]\nplain = \"com.example:plain:1.0\"\n"))).isEmpty()
    }

    @Test
    fun `only text and rich version tables can pin a version`() {
        val versions = catalogVersions(catalog(temporary, "[versions]\ndetekt = \"2.0.0\"\nrevision = 7\nopen = { reject = [\"1.0\"] }\n"))

        assertThat(versions).containsExactly("detekt", "2.0.0")
    }

    @Test
    fun `returns no pins without a catalog and rereads pins when notified of a catalog change`() {
        val toolchain = Toolchain(SPANS, Duration.ofHours(1))
        val written = catalog(temporary, "[versions]\ndetekt = \"2.0.0\"\n")
        val absent = written.resolveSibling("absent.versions.toml")
        val first = toolchain.versions(written)
        written.writeText("[versions]\ndetekt = \"2.1.0\"\n")
        Files.setLastModifiedTime(written, FileTime.from(Files.getLastModifiedTime(written).toInstant() + Duration.ofSeconds(2)))

        val believed = toolchain.versions(written)
        toolchain.changed(written)

        assertThat(toolchain.versions(absent)).isEmpty()
        assertThat(first).containsExactly("detekt", "2.0.0")
        assertThat(believed).isEqualTo(first)
        assertThat(toolchain.versions(written)).containsExactly("detekt", "2.1.0")
    }
}
