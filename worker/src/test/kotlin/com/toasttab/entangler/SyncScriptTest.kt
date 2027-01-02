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
import com.google.common.truth.Truth.assertWithMessage
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.UNREAD_ONLINE
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.analyzer.api.strings
import com.toasttab.entangler.analyzer.buf.buf
import com.toasttab.entangler.analyzer.detekt.detekt
import com.toasttab.entangler.analyzer.spotless.SpotlessFormat
import com.toasttab.entangler.analyzer.spotless.spotless
import com.toasttab.entangler.workspace.ProjectReport
import com.toasttab.entangler.workspace.WiringReader
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.Base64
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

private class SyncedBuilds(
    directory: Path
) {
    val formatted: FormattedRepository by lazy { FormattedRepository(FormattedBuild(directory.resolve("formatted"), RULES)) }
    val synced: ProjectWiring by lazy { formatted.build.rootProject() }
    val protobufRepository: ProtobufRepository by lazy { ProtobufRepository(directory.resolve("protobuf")) }
}

private lateinit var builds: SyncedBuilds

private val formatted: FormattedRepository
    get() = builds.formatted

private val synced: ProjectWiring
    get() = builds.synced

private val protobufRepository: ProtobufRepository
    get() = builds.protobufRepository

private fun format(name: String): SpotlessFormat =
    synced.spotless!!.formats.single { it.name == name }

class SyncScriptTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `reports each Spotless format's steps, inputs, encoding and line endings`() {
        val spotless = synced.spotless!!

        assertThat(spotless.formats.map { it.name }).containsExactly("kotlin", "notes", "licensed").inOrder()
        assertThat(spotless.formats.map { format -> format.steps.map { it.name } })
            .containsExactly(
                listOf("ktlint"),
                listOf("trimTrailingWhitespace", "endWithNewline"),
                listOf("com.diffplug.spotless.generic.LicenseHeaderStep")
            )
            .inOrder()
        assertThat(spotless.formats.map { it.ending to it.encoding }.distinct()).containsExactly("GIT_ATTRIBUTES_FAST_ALLSAME" to "UTF-8")
        assertThat(spotless.formats.map { it.unable }).containsExactly(null, null, null).inOrder()
        assertThat(format("kotlin").covers("src/main/kotlin/A.kt")).isTrue()
        assertThat(format("kotlin").covers("other/src/main/kotlin/B.kt")).isFalse()
        assertThat(format("notes").covers("notes/a.txt")).isTrue()
        assertThat(spotless.lib.filter { it.substringAfterLast('/').startsWith("spotless-lib-") }).isNotEmpty()
    }

    @Test
    fun `reads a format after requesting its task triggers Spotless setup`() {
        val lists = formatted.build.otherProject().spotless!!.formats.single()

        assertThat(lists.steps.map { it.name }).containsExactly("endWithNewline")
        assertThat(lists.covers("other/names.list")).isTrue()
        assertThat(lists.covers("names.list")).isFalse()
    }

    @Test
    fun `records step files with checkout files relative to the checkout`() {
        val state = formatted.build.state(format("kotlin").steps.single().state)
        val written = String(Base64.getDecoder().decode(state.str("bytes")), Charsets.ISO_8859_1)

        assertThat(state.strings("local")).containsExactly(".editorconfig", "built/com/example/rules/1.0/rules-1.0.jar").inOrder()
        assertThat(state.strings("fetched").filterNot { it.startsWith("${formatted.build.ktlintRepository}/") }).isEmpty()
        assertThat(state.strings("fetched").map { it.substringAfterLast('/') }).contains("ktlint-cli-$KTLINT.jar")
        assertThat(written).doesNotContain(formatted.build.root.toString())
        assertThat(written).contains("/@entangler-checkout@/.editorconfig")
    }

    @Test
    fun `ignores jars in configurations named for Spotless because Spotless resolves no step files there`() {
        val state = formatted.build.state(format("kotlin").steps.single().state)

        assertThat((state.strings("local") + state.strings("fetched")).filter { "hooked" in it }).isEmpty()
    }

    @Test
    fun `reports unresolved format steps as unread even offline when network access cannot help`() {
        val build = FormattedBuild(temporary, "com.example:missing:1.0")

        build.sync("--offline").build()
        val unread = build.rootProject()
        val formats = unread.spotless!!.formats

        assertThat(formats.single { it.name == "kotlin" }.unable).isNotNull()
        assertThat(formats.single { it.name == "notes" }.unable).isNull()
        assertThat(unread.tasks["spotlessNotesCheck"]).containsExactly("spotless")
        assertThat(unread.tasks).doesNotContainKey("spotlessKotlinCheck")
        assertThat(unread.umbrellas).contains("spotlessCheck")
    }

    @Test
    fun `saves the sync with other tasks and the reason a compile classpath was unavailable offline`() {
        val unfetched = "\nsourceSets { extra }\ndependencies { extraImplementation 'com.example:missing:1.0' }\n"
        val build = FormattedBuild(temporary, RULES, "http://127.0.0.1:9/elsewhere", unfetched)
        build.root.resolve("gradle.properties").writeText("kotlin.stdlib.default.dependency=false\n")

        build.sync("--offline").build()
        val project = build.rootProject()

        assertWithMessage(project.unread.toString()).that(project.classpaths.keys).containsExactly("compileKotlin", "compileTestKotlin")
        assertThat(project.unread.keys).containsExactly("compileExtraKotlin")
        assertThat(
            project.unread.getValue("compileExtraKotlin")
        ).contains("No cached version of com.example:missing:1.0 available for offline mode")
        assertThat(project.unread("src/extra/kotlin/A.kt")?.first).isEqualTo("compileExtraKotlin")
        assertThat(project.unread("src/main/kotlin/A.kt")).isNull()
    }

    @Test
    fun `the model records online sync as the reason each compile classpath was skipped`() {
        val build = FormattedBuild(temporary, RULES)

        build.sync().build()
        val project = build.rootProject()

        assertThat(project.classpaths).isEmpty()
        assertThat(project.unread).containsExactly("compileKotlin", UNREAD_ONLINE, "compileTestKotlin", UNREAD_ONLINE)
    }

    @Test
    fun `offline sync fails with an offline error when Gradle needs to download format steps`() {
        val build = FormattedBuild(temporary, "com.example:missing:1.0", "http://127.0.0.1:9/elsewhere")

        val offline = build.sync("--offline").buildAndFail()

        assertThat(offline.output).contains("No cached version of com.example:missing:1.0 available for offline mode")
    }

    @Test
    fun `sync reports the same files when Gradle reuses the configuration cache with isolated projects`() {
        val build = FormattedBuild(temporary.resolve("build"), RULES)
        val flags = arrayOf("--configuration-cache", "-Dorg.gradle.unsafe.isolated-projects=true")

        val outside = temporary.resolve("reports").createDirectories().toRealPath().resolve("reported")

        val first = syncOf(build.root, outside, *flags).build()
        val reported = build.reportedFiles(first.output, outside)
        outside.toFile().deleteRecursively()
        val second = syncOf(build.root, outside, *flags).build()

        assertThat(first.output).contains(CONFIGURED)
        assertThat(second.output).doesNotContain(CONFIGURED)
        assertThat(reported.keys).containsAtLeast("%.json", "%other.json")
        assertThat(build.reportedFiles(second.output, outside)).isEqualTo(reported)
    }

    @Test
    fun `reconfigures the requested project once per distinct argument value`() {
        val build = FormattedBuild(temporary, RULES)
        val flags = arrayOf("--configuration-cache", "-Dorg.gradle.unsafe.isolated-projects=true")
        val named = "-Dentangler.again.:other=1"

        build.sync(*flags).build()
        val first = build.sync(*flags, named).build()
        val second = build.sync(*flags, named).build()

        assertThat(first.output).contains(CONFIGURED)
        assertThat(second.output).doesNotContain(CONFIGURED)
    }

    @Test
    fun `includes build directory contents and Gradle output in the failure when sync reports are missing`() {
        val build = FormattedBuild(temporary, RULES)

        val failure = assertThrows<AssertionError> { build.reportedFiles("what Gradle printed") }

        assertThat(failure).hasMessageThat().startsWith("${build.reported} is not there after the sync. ${build.root} holds [")
        assertThat(failure).hasMessageThat().endsWith("Gradle printed: what Gradle printed")
    }

    @Test
    fun `reports KSP and kapt tasks as source generators for their source sets`() {
        val root = temporary.resolve("generating").createDirectories().toRealPath()
        val reported = root.resolve("reported")
        root.resolve("settings.gradle").writeText("rootProject.name = 'generating'\n")
        root.resolve("build.gradle").writeText(
            """
            plugins {
                id 'org.jetbrains.kotlin.jvm'
                id 'org.jetbrains.kotlin.kapt'
                id 'com.google.devtools.ksp'
                id 'java-test-fixtures'
            }

            dependencies {
                ksp files('processor.jar')
                kspTest files('processor.jar')
                kspTestFixtures files('processor.jar')
            }
            """.trimIndent()
        )

        syncOf(root, reported).build()
        val project = WiringReader(builtIn.parsers).project("", ProjectReport.of(parseObject(reported.resolve("%.json").readText())!!))

        assertThat(project.generates)
            .containsExactly("kaptKotlin", "kaptTestFixturesKotlin", "kaptTestKotlin", "kspKotlin", "kspTestFixturesKotlin", "kspTestKotlin")
            .inOrder()
        assertThat(project.compiles).containsAtLeast("compileKotlin", "compileTestFixturesKotlin", "compileTestKotlin")
    }

    @Test
    fun `JVM test fixtures have a separate jar and task, and tests list main and test fixtures as friends`() {
        val root = temporary.resolve("lending").createDirectories().toRealPath()
        val reported = root.resolve("reported")
        root.resolve("settings.gradle").writeText("rootProject.name = 'lending'\ninclude ':lender', ':user'\n")
        root.resolve("lender").createDirectories().resolve("build.gradle").writeText(
            """
            plugins {
                id 'org.jetbrains.kotlin.jvm'
                id 'java-test-fixtures'
            }
            """.trimIndent()
        )
        root.resolve("user").createDirectories().resolve("build.gradle").writeText(
            """
            plugins {
                id 'org.jetbrains.kotlin.jvm'
            }

            dependencies {
                testImplementation testFixtures(project(':lender'))
            }
            """.trimIndent()
        )

        syncOf(root, reported).build()
        val lender = WiringReader(builtIn.parsers).project("", ProjectReport.of(parseObject(reported.resolve("%lender.json").readText())!!))

        assertThat(lender.fixtures).containsExactly(listOf("lender/build/libs/lender-test-fixtures.jar"))
        assertThat(lender.offers).containsExactly(listOf("lender/build/libs/lender.jar"))
        assertThat(lender.builders)
            .containsExactly(
                "lender/build/libs/lender.jar",
                ":lender:jar",
                "lender/build/libs/lender-test-fixtures.jar",
                ":lender:testFixturesJar",
            )
        assertThat(lender.sources?.get("compileTestFixturesKotlin")).contains("lender/src/testFixtures/kotlin")
        assertThat(lender.friends?.get("compileKotlin")).isEmpty()
        assertThat(lender.friends?.get("compileTestFixturesKotlin")).contains("lender/build/classes/kotlin/main")
        assertThat(
            lender.friends?.get("compileTestKotlin")
        ).containsAtLeast("lender/build/classes/kotlin/main", "lender/build/classes/kotlin/testFixtures")
    }

    @Test
    fun `reports each Kotlin compile task's configured source directories regardless of name`() {
        val root = temporary.resolve("renaming").createDirectories().toRealPath()
        val reported = root.resolve("reported")
        root.resolve("settings.gradle").writeText("rootProject.name = 'renaming'\n")
        root.resolve("build.gradle").writeText(
            """
            plugins {
                id 'org.jetbrains.kotlin.jvm'
            }

            kotlin.sourceSets.test.kotlin.srcDirs = ['src/test/scenarios']
            """.trimIndent()
        )

        syncOf(root, reported).build()
        val project = WiringReader(builtIn.parsers).project("", ProjectReport.of(parseObject(reported.resolve("%.json").readText())!!))

        assertThat(project.sources?.get("compileTestKotlin")).containsExactly("src/test/scenarios")
        assertThat(project.sources?.get("compileKotlin")).containsExactly("src/main/kotlin", "src/main/java")
    }

    @Test
    fun `distinguishes the detekt task run by check from tasks registered for each source set`() {
        val detekt = synced.detekt!!

        assertThat(detekt.plain.map { it.name }).containsExactly("detekt")
        assertThat(detekt.typed.map { it.name }).isEmpty()
        assertThat(synced.tasks["detektMain"]).containsExactly("detekt-tr")
    }

    @Test
    fun `reports detekt jars at the paths Gradle resolved for the plugin`() {
        val detekt = synced.detekt!!
        val jars = detekt.classpath.map(Path::of)

        assertThat(detekt.unable).isNull()
        assertThat(jars.map { it.name }).contains("detekt-cli-$DETEKT_VERSION.jar")
        assertThat(jars.size).isGreaterThan(1)
        assertThat(jars.filterNot { it.exists() }).isEmpty()
        assertThat(detekt.pluginClasspath).isEmpty()
    }

    @Test
    fun `distinguishes analyzer-only tasks from tasks that do other work`() {
        assertThat(synced.tasks["detekt"]).containsExactly("detekt")
        assertThat(synced.tasks["spotlessCheck"]).containsExactly("spotless")
        assertThat(synced.tasks["analyze"]).containsExactly("detekt", "spotless")
        assertThat(synced.tasks).doesNotContainKey("check")
        assertThat(synced.umbrellas).containsAtLeast("check", "build", "everything")
    }

    @Test
    fun `reports buf's executable, config and generated workspace when the protobuf plugin is present`() {
        val service = protobufRepository.build.project("service")
        val buf = service.buf!!

        assertThat(buf.unable).isNull()
        val exe = Path.of(buf.exe!!)
        assertThat(exe.name).isEqualTo(protobufRepository.exeName())
        assertThat(exe.exists()).isTrue()
        assertThat(Path.of(buf.config!!).readText()).isEqualTo(STANDARD_RULES)
        assertThat(buf.formats).isFalse()
        assertThat(buf.modules.filter { it.linted }.map { it.dir to it.name }).contains("service/src/main/proto" to "src-main-proto")
        assertThat(buf.modules.single { it.dir == EXTRACTED }.name).isEqualTo("build-extracted--include--protos-main")
        assertThat(buf.modules.single { it.dir == EXTRACTED }.linted).isFalse()
        assertThat(buf.workspace).contains("STANDARD")
        assertThat(buf.workspace).contains("path: \"src-main-proto\"")
        assertThat(service.tasks["bufLint"]).containsExactly("buf")
        assertThat(service.tasks.keys).containsNoneOf("bufFormatCheck", "bufFormatApply")
    }

    @Test
    fun `reports the checkout-relative buf config path and content hash`() {
        val buf = protobufRepository.build.project("local").buf!!

        assertThat(buf.config).isEqualTo("local/buf.yaml")
        assertThat(buf.configHash).isEqualTo(sha256(STANDARD_RULES))
        assertThat(buf.workspace).contains("STANDARD")
    }

    @Test
    fun `with only the buf plugin, lint and format run in the project directory`() {
        val schema = protobufRepository.build.project("schema")
        val buf = schema.buf!!

        assertThat(buf.dir).isEqualTo("schema")
        assertThat(buf.workspace).isNull()
        assertThat(buf.modules).isEmpty()
        assertThat(buf.config).isEqualTo("schema/buf.yaml")
        assertThat(buf.workspaceFile).isFalse()
        assertThat(buf.formats).isTrue()
        assertThat(schema.tasks.filterValues { it == setOf("buf") }.keys).containsExactly("bufLint", "bufFormatCheck", "bufFormatApply", "check")
    }

    @Test
    fun `lists the buf executable as an input to the Spotless buf step`() {
        val service = protobufRepository.build.project("service")
        val step = service.spotless!!.formats.single { it.name == "protobuf" }.steps.single()

        assertThat(step.name).isEqualTo("buf")
        assertThat(protobufRepository.build.state(step.state).strings("fetched")).containsExactly(service.buf!!.exe)
    }

    companion object {
        @JvmStatic
        @TempDir
        lateinit var shared: Path

        @JvmStatic
        @BeforeAll
        fun prepare() {
            builds = SyncedBuilds(shared)
        }
    }
}
