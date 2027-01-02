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

package com.toasttab.entangler.analyzer.spotless.sync

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.sync.Checkout
import com.toasttab.entangler.sync.all
import com.toasttab.entangler.sync.at
import com.toasttab.entangler.sync.field
import com.toasttab.entangler.sync.parsed
import com.toasttab.entangler.sync.sha256
import org.gradle.api.Task
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.ObjectInputStream
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.Base64
import java.util.jar.JarOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile

class SpotlessTest(
    @param:TempDir private val temporary: Path
) {
    private val checkout = Checkout(temporary.resolve("checkout").createDirectories())
    private val project = checkout.project
    private val fetched = temporary.resolve("ktlint.jar").createFile().toRealPath().toFile()

    private fun format(name: String, steps: List<Any>, format: FormatExtension): Pair<String, FormatExtension> {
        val base = "spotless${name.replaceFirstChar(Char::uppercaseChar)}"
        project.tasks.register(base, SpotlessTask::class.java) { it.stepsInternalRoundtrip = Roundtrip(steps) }
        project.tasks.register("${base}Check", Task::class.java)
        project.tasks.register("${base}Apply", Task::class.java)
        return name to format
    }

    private fun spotless(vararg formats: Pair<String, FormatExtension>) {
        project.extensions.add("spotless", SpotlessExtension(formats.toMap()))
    }

    @Test
    fun `reports the ratchet commit and suppressions with file paths relative to the checkout`() {
        val beside = checkout.child("beside")
        val left = listOf(LintSuppression("*", "ktlint", "standard:max-line-length"), LintSuppression("src/Long.kt", "*", "*"))
        beside.extensions.add("spotless", SpotlessExtension(mapOf("kotlin" to FormatExtension("src", null, null, null, "origin/main", left))))
        spotless("notes" to FormatExtension("notes", null, null, null))

        val ratcheted = checkout.reported(beside).at("sections").at("spotless").all("formats").single()
        val plain = checkout.reported().at("sections").at("spotless").all("formats").single()

        assertThat(ratcheted["ratchet"]).isEqualTo("origin/main")
        assertThat(ratcheted["suppressed"]).isEqualTo(
            listOf(
                mapOf("path" to "*", "step" to "ktlint", "code" to "standard:max-line-length"),
                mapOf("path" to "beside/src/Long.kt", "step" to "*", "code" to "*")
            )
        )
        assertThat(plain).doesNotContainKey("ratchet")
        assertThat(plain["suppressed"]).isEqualTo(emptyList<Any>())
    }

    @Test
    fun `reports format steps, targets, exclusions, line endings and encoding`() {
        val kotlin = FormatExtension(project.fileTree("src") { it.include("**/*.kt") }, project.files("src/generated"), null, null)
        val notes = FormatExtension("notes", null, "WINDOWS", Charsets.ISO_8859_1)
        spotless(
            format("kotlin", listOf(Step("ktlint", emptyList(), emptyList())), kotlin),
            format("notes", listOf(Step("trim", emptyList(), emptyList()), Step("end", emptyList(), emptyList())), notes)
        )

        val reported = checkout.reported()
        val formats = reported.at("sections").at("spotless").all("formats")

        assertThat(formats.map { it["name"] }).containsExactly("kotlin", "notes").inOrder()
        assertThat(formats.map { format -> format.all("steps").map { it["name"] } })
            .containsExactly(listOf("ktlint"), listOf("trim", "end"))
            .inOrder()
        assertThat(formats.map { it["ending"] to it["encoding"] }).containsExactly("UNIX" to "UTF-8", "WINDOWS" to "ISO-8859-1").inOrder()
        assertThat(formats[0]["targets"]).isEqualTo(listOf(mapOf("path" to "src", "includes" to listOf("**/*.kt"))))
        assertThat(formats[0]["excluded"]).isEqualTo(listOf(mapOf("path" to "src/generated")))
        assertThat(formats[1]["targets"]).isEqualTo(listOf(mapOf("path" to "notes")))
        assertThat(formats.map { it.containsKey("unable") }).containsExactly(false, false)
        assertThat(reported.at("tasks").filterValues { it == listOf("spotless") }.keys).containsExactly(
            "spotlessKotlin",
            "spotlessKotlinCheck",
            "spotlessKotlinApply",
            "spotlessNotes",
            "spotlessNotesCheck",
            "spotlessNotesApply"
        )
    }

    @Test
    fun `writes each step once by content hash and records the files it references`() {
        val step = Step("ktlint", listOf(File(checkout.root, ".editorconfig"), fetched), listOf("${checkout.root}/build/rules.jar"))
        val same = Step("ktlint", listOf(File(checkout.root, ".editorconfig"), fetched), listOf("${checkout.root}/build/rules.jar"))
        spotless(
            format("kotlin", listOf(step), FormatExtension(null, null, null, null)),
            format("scripts", listOf(same, Step("end", emptyList(), emptyList())), FormatExtension(null, null, null, null))
        )

        val model = checkout.reader().read()
        val ids =
            parsed(model.project).at("sections").at("spotless").all("formats").map { format ->
                format.all("steps").map { it["state"] as String }
            }
        val state = parsed(model.shared.getValue("spotless").getValue(ids[0].single()))
        val written = ObjectInputStream(ByteArrayInputStream(Base64.getDecoder().decode(state["bytes"] as String))).use { it.readObject() }

        assertThat(ids[1].first()).isEqualTo(ids[0].single())
        assertThat(model.shared.getValue("spotless").keys).containsExactlyElementsIn(ids.flatten().distinct())
        assertThat(ids[0].single()).isEqualTo(sha256(Base64.getDecoder().decode(state["bytes"] as String)).take(16))
        assertThat(state["local"]).isEqualTo(listOf(".editorconfig", "build/rules.jar"))
        assertThat(state["fetched"]).isEqualTo(listOf(fetched.path))
        assertThat(written.field("files")).isEqualTo(listOf(File("/@entangler-checkout@/.editorconfig"), fetched))
        assertThat(written.field("paths")).isEqualTo(listOf("/@entangler-checkout@/build/rules.jar"))
    }

    @Test
    fun `finds Spotless jars through the steps' class loader`() {
        val directory = temporary.resolve("spotless-jars").createDirectories().toRealPath().toFile()
        val jars = listOf("spotless-lib-4.12.0.jar", "durian-core-1.2.0.jar", "kotlin-stdlib-2.5.0.jar").map { File(directory, it) }
        jars.forEach { JarOutputStream(it.outputStream()).close() }
        val classes = listOf(Step::class.java, Unit::class.java).map { it.protectionDomain.codeSource.location }
        val loader = URLClassLoader((classes + jars.map { it.toURI().toURL() }).toTypedArray(), ClassLoader.getPlatformClassLoader())
        val step =
            loader
                .loadClass(Step::class.java.name)
                .getConstructor(String::class.java, List::class.java, List::class.java)
                .newInstance("ktlint", emptyList<File>(), emptyList<String>())
        spotless(format("kotlin", listOf(step), FormatExtension(null, null, null, null)))

        assertThat(checkout.reported().at("sections").at("spotless")["lib"]).isEqualTo(
            listOf("durian-core-1.2.0.jar", "spotless-lib-4.12.0.jar").map {
                "$directory/$it"
            }
        )
    }

    @Test
    fun `reports a format as unread when its steps cannot be read, even offline`() {
        project.tasks.register("spotlessKotlinCheck", Task::class.java)
        spotless("kotlin" to FormatExtension("src", null, null, null))
        project.gradle.startParameter.isOffline = true

        val reported = checkout.reported()
        val format = reported.at("sections").at("spotless").all("formats").single()

        assertThat(format["unable"] as String).contains("spotlessKotlin")
        assertThat(format).doesNotContainKey("steps")
        assertThat(format["targets"]).isEqualTo(listOf(mapOf("path" to "src")))
        assertThat(reported.at("tasks")).isEmpty()
    }

    @Test
    fun `flags a format as unreadable but keeps its steps if patterns can't express its scope`() {
        val tested = project.fileTree("src") { it.include { element -> element.name.startsWith("A") } }
        spotless(format("kotlin", listOf(Step("ktlint", emptyList(), emptyList())), FormatExtension(tested, null, null, null)))

        val format = checkout.reported().at("sections").at("spotless").all("formats").single()

        assertThat(format["unable"]).isEqualTo("what it covers is narrowed by more than patterns tell")
        assertThat(format["targets"]).isEqualTo(listOf(mapOf("path" to "src", "inexact" to true)))
        assertThat(format.all("steps").map { it["name"] }).containsExactly("ktlint")
    }

    @Test
    fun `omits Spotless when absent and lists no jars when there are no formats`() {
        val other = checkout.child("other")
        other.extensions.add("spotless", SpotlessExtension(emptyMap()))

        assertThat(checkout.reported().at("sections")["spotless"]).isNull()
        assertThat(checkout.reported(other).at("sections")["spotless"]).isEqualTo(
            mapOf(
                "lib" to emptyList<String>(),
                "formats" to emptyList<Any>()
            )
        )
    }
}
