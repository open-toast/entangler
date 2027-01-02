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
import com.toasttab.entangler.analyzer.api.Held
import com.toasttab.entangler.analyzer.api.SourceKind
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.NO_SCRIPT
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.StoredModel
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.WiringReader
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val WRITTEN = 1_700_000_000_000L
private const val UNIT_TESTS = "compileDebugUnitTestKotlin"
private const val GIVEN =
    """{
  "projects": [
    {"path": ":app", "dir": "app", "offers": [["app/build/jars/debug/classes.jar", "app/build/jars/debug/R.jar"]],
     "fixtures": [["app/build/jars/debugTestFixtures/fixtures.jar"]],
     "compiles": ["compileDebugJavaWithJavac", "compileDebugJourneyTestJavaWithJavac", "compileDebugJourneyTestKotlin", "compileDebugKotlin",
       "compileDebugTestFixturesKotlin", "compileDebugUnitTestKotlin"],
     "generates": ["kspDebugJourneyTestKotlin"],
     "friends": {"compileDebugUnitTestKotlin": ["app/build/jars/debug/classes.jar", "app/build/jars/debugTestFixtures/fixtures.jar"]},
     "sources": {"compileDebugKotlin": ["app/src/main/code"], "compileDebugUnitTestKotlin": ["app/src/test/kotlin", "/elsewhere/generated"],
       "compileDebugTestFixturesKotlin": ["app/src/testFixtures/kotlin"], "compileDebugJourneyTestKotlin": ["app/src/journeyTest/kotlin"]},
     "outputs": {"compileDebugKotlin": "app/build/out/debug", "compileDebugUnitTestKotlin": "app/build/out/debugUnitTest",
       "compileDebugJourneyTestKotlin": "app/build/out/debugJourneyTest", "compileDebugTestFixturesKotlin": "app/build/out/debugTestFixtures"},
     "classpaths": {
       "compileDebugKotlin": ["/sdk/android.jar", "app/build/jars/debug/R.jar"],
       "compileDebugJourneyTestKotlin": ["app/build/jars/debug/classes.jar"],
       "compileDebugSoloTestKotlin": [],
       "compileDebugUnitTestKotlin": ["/sdk/android.jar", "app/build/jars/debug/classes.jar", "app/build/jars/debugTestFixtures/fixtures.jar",
         "lib/build/libs/lib.jar", "app/build/generated/ksp/debugUnitTest/classes", "plain/build/classes/kotlin/main", "plain/build/classes/java/main"]}},
    {"path": ":lib", "dir": "lib", "classes": ["lib/build/classes"], "offers": [["lib/build/libs/lib.jar"]], "compiles": ["compileKotlin"]},
    {"path": ":plain", "dir": "plain", "classes": ["plain/build/classes/kotlin/main", "plain/build/classes/java/main"],
     "compiles": ["compileKotlin", "compileTestFixturesKotlin", "compileTestKotlin"],
     "sources": {"compileKotlin": ["plain/src/main/kotlin"], "compileTestKotlin": ["plain/src/test/kotlin"]},
     "outputs": {"compileKotlin": "plain/build/classes/kotlin/main", "compileJava": "plain/build/classes/java/main"},
     "offers": [["plain/build/libs/plain.jar"]], "fixtures": [["plain/build/libs/plain-test-fixtures.jar"]],
     "builders": {"plain/build/libs/plain.jar": ":plain:jar", "plain/build/libs/plain-test-fixtures.jar": ":plain:testFixturesJar"},
     "classpaths": {"compileTestKotlin": ["plain/build/classes/kotlin/main"],
       "compileIntegrationTestKotlin": ["plain/build/libs/plain.jar", "plain/build/libs/plain-test-fixtures.jar"],
       "compileTestFixturesKotlin": ["plain/build/classes/kotlin/main", "plain/build/generated/R.jar", "plain/build/generated/classes"]}}
  ]
}"""

class GivenClasspathTest(
    @TempDir temporary: Path
) {
    private val root: Path = temporary.resolve("given").createDirectories().toRealPath()
    private val worktree = Worktree(SPANS, root, Repo(root, Unwatched))
    private val wiring =
        Wiring(
            SPANS,
            listOf(WiringReader(builtIn.parsers).build("", StoredModel.read(GIVEN)!!)),
            emptyList(),
            builtIn,
            { NO_SCRIPT },
        ) { Instant.EPOCH }
    private val models = ModuleModels(SPANS, Duration.ZERO, Runnable::run, ::monotonic, InstantSource.system(), { emptyList() }) { wiring }

    private fun file(relPath: String, modified: Long = WRITTEN): Path =
        root.resolve(relPath).also {
            it.parent.createDirectories()
            it.writeText("")
            Files.setLastModifiedTime(it, FileTime.fromMillis(modified))
        }

    @Test
    fun `keeps existing synced classpath entries in task order and appends the task's output`() {
        val classes = file("app/build/jars/debug/classes.jar")
        val fixtures = file("app/build/jars/debugTestFixtures/fixtures.jar")
        val library = file("lib/build/libs/lib.jar")
        val plain = file("plain/build/classes/kotlin/main/META-INF/plain.kotlin_module").parent.parent
        val own = file("app/build/out/debugUnitTest/META-INF/app.kotlin_module").parent.parent
        listOf("app/src/main/code", "app/src/test/kotlin", "app/src/testFixtures/kotlin").forEach { root.resolve(it).createDirectories() }

        val given = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))

        assertThat(given.entries).containsExactly(Path.of("/sdk/android.jar"), classes, fixtures, library, plain, own).inOrder()
        assertThat(given.friends).containsExactly(classes, fixtures, own).inOrder()
        assertThat(
            given.sources
        ).containsExactly(root.resolve("app/src/main/code"), root.resolve("app/src/test/kotlin"), root.resolve("app/src/testFixtures/kotlin"))
        assertThat(given.unbuilt).isEmpty()
        assertThat(given.uses).containsExactly("lib", "plain")
        assertThat(
            given.built.map {
                it.set.named
            }
        ).containsExactly("the debug classes of app", "the debug test fixtures of app", "the classes of lib", "the classes of plain")
        assertThat(listOf(given.variant, given.task, given.module)).containsExactly("debug", UNIT_TESTS, "app").inOrder()
        assertThat(listOf(given.modeled, given.test, given.android)).containsExactly(true, true, true)
        assertThat(given.compiled).isEqualTo(WRITTEN)
        assertThat(given.itself?.let { listOf(it.set.task, it.compiled, it.inputs) })
            .containsExactly(":app:$UNIT_TESTS", WRITTEN, given.inputs)
            .inOrder()
        assertThat(given.origin).isEqualTo(root.resolve("app"))
    }

    @Test
    fun `uses class file timestamps including Java's when a directory lacks the Kotlin compiler marker`() {
        file("app/build/out/debugUnitTest/META-INF/app.kotlin_module")
        file("plain/build/classes/kotlin/main/plain/Kept.class", WRITTEN + 2_000)
        file("plain/build/classes/java/main/plain/Old.class", WRITTEN - 3_000)
        file("plain/build/classes/java/main/plain/New.class", WRITTEN + 5_000)

        val given = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))

        val plain = given.built.filter { it.set.module == "plain" }
        assertThat(plain.map { listOf(it.compiled, it.oldest) }).containsExactly(listOf(WRITTEN + 5_000, WRITTEN - 3_000))
        assertThat(given.uses).contains("plain")
    }

    @Test
    fun `maps each source set classpath entry to its synced jar or compiler task if known`() {
        file("app/build/out/debugUnitTest/META-INF/app.kotlin_module")
        val library = file("lib/build/libs/lib.jar", WRITTEN + 1_000)
        val kotlin = file("plain/build/classes/kotlin/main/plain/Kept.class", WRITTEN + 2_000).parent.parent
        val java = file("plain/build/classes/java/main/plain/Old.class", WRITTEN - 3_000).parent.parent
        val jar = file("plain/build/libs/plain.jar", WRITTEN + 4_000)
        val fixtures = file("plain/build/libs/plain-test-fixtures.jar", WRITTEN + 5_000)

        val tests = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))
        val suite = checkNotNull(models.compiled(worktree, "plain", "compileIntegrationTestKotlin"))

        assertThat(tests.built.filter { it.set.module != "app" }.flatMap { it.held })
            .containsExactly(
                Held(library, WRITTEN + 1_000, null),
                Held(kotlin, WRITTEN + 2_000, ":plain:compileKotlin"),
                Held(java, WRITTEN - 3_000, ":plain:compileJava"),
            )
            .inOrder()
        assertThat(suite.built.flatMap { it.held })
            .containsExactly(Held(jar, WRITTEN + 4_000, ":plain:jar"), Held(fixtures, WRITTEN + 5_000, ":plain:testFixturesJar"))
            .inOrder()
        assertThat(tests.itself?.held).containsExactly(Held(root.resolve("app/build/out/debugUnitTest"), WRITTEN, ":app:$UNIT_TESTS"))
    }

    @Test
    fun `reports a module with missing classes only as unbuilt`() {
        file("app/build/out/debugUnitTest/META-INF/app.kotlin_module")

        val given = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))

        assertThat(given.uses).containsExactly("lib", "plain")
        assertThat(given.built.map { it.set.module }).containsNoneOf("lib", "plain")
        assertThat(given.unbuilt.map { it.named }).containsAtLeast("the classes of lib", "the classes of plain")
        assertThat(given.unsure).isEmpty()
    }

    @Test
    fun `reports unknown compile time for an empty class directory with no synced task`() {
        file("app/build/out/debugUnitTest/META-INF/app.kotlin_module")
        root.resolve("lib/build/classes").createDirectories()

        val given = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))

        assertThat(given.built.map { it.set.module }).doesNotContain("lib")
        assertThat(given.unbuilt.map { it.named }).doesNotContain("the classes of lib")
        assertThat(
            given.unsure
        ).containsExactly("cannot tell whether the classes of lib are behind their sources, as nothing says when they were compiled")
    }

    @Test
    fun `empty class directories are current when their tasks have no sources`() {
        file("app/build/out/debugUnitTest/META-INF/app.kotlin_module")
        root.resolve("plain/build/classes/kotlin/main").createDirectories()
        root.resolve("plain/build/classes/java/main").createDirectories()
        file("plain/src/main/kotlin/plain/notes.txt")

        val given = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))

        assertThat(given.built.map { it.set.module }).doesNotContain("plain")
        assertThat(given.unbuilt.map { it.named }).doesNotContain("the classes of plain")
        assertThat(given.unsure).isEmpty()
    }

    @Test
    fun `reports an unbuilt module and names the task with sources but no output directory`() {
        file("app/build/out/debugUnitTest/META-INF/app.kotlin_module")
        root.resolve("plain/build/classes/kotlin/main").createDirectories()
        val sources = file("plain/src/main/kotlin/plain/Held.java").parent.parent

        val given = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))

        assertThat(given.unbuilt.filter { it.module == "plain" }.map { "${it.named} (${it.task}) ${it.sources}" })
            .containsExactly("the classes of plain (:plain:compileJava) [$sources]")
        assertThat(given.unsure).isEmpty()
    }

    @Test
    fun `reports an unbuilt module if one compiler built but another has sources and no output directory`() {
        file("app/build/out/debugUnitTest/META-INF/app.kotlin_module")
        file("plain/build/classes/kotlin/main/META-INF/plain.kotlin_module")
        file("plain/build/classes/kotlin/main/plain/Kept.class")
        file("plain/src/main/kotlin/plain/Held.java")
        file("plain/src/main/kotlin/plain/Kept.kt")

        val given = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))

        assertThat(given.built.map { it.set.module }).contains("plain")
        assertThat(given.unbuilt.filter { it.module == "plain" }.map { "${it.named} (${it.task})" })
            .containsExactly("the classes of plain (:plain:compileJava)")
    }

    @Test
    fun `counts source sets and those with unknown class freshness across classpath reads until queried`() {
        file("app/build/out/debugUnitTest/META-INF/app.kotlin_module")
        file("lib/build/libs/lib.jar")
        file("app/build/jars/debug/classes.jar")
        root.resolve("plain/build/classes/kotlin/main").createDirectories()
        file("plain/src/main/kotlin/plain/notes.txt")
        val before = models.counted()

        models.compiled(worktree, "app", UNIT_TESTS)
        models.reread(worktree, "app", "src/test", UNIT_TESTS)
        models.compiled(worktree, "app", UNIT_TESTS)

        assertThat(before).isNull()
        assertThat(models.counted())
            .isEqualTo(
                "classpaths read since the sync before hold the classes of 3 source sets: nothing says when those of 0 were compiled, " +
                    "and no sync read what those of 1 are compiled from"
            )
        assertThat(models.counted()).isNull()
    }

    @Test
    fun `cannot verify jar freshness without synced build information or a lint model for the module`() {
        file("app/build/out/debugUnitTest/META-INF/app.kotlin_module")
        file("lib/build/libs/lib.jar")
        file("plain/build/classes/kotlin/main/META-INF/plain.kotlin_module")

        val given = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))

        assertThat(given.built.map { it.set.module }).containsAtLeast("lib", "plain")
        assertThat(given.unsure)
            .containsExactly("cannot tell whether the classes of lib are behind their sources, as no sync read what they are compiled from")
    }

    @Test
    fun `cannot check JVM or Android fixture jars without a compile task linked to sources by sync`() {
        val moved =
            GIVEN
                .replace("app/build/jars/debugTestFixtures/fixtures.jar", "app/build/jars/shared/fixtures.jar")
                .replace(
                    """"compileKotlin", "compileTestFixturesKotlin", "compileTestKotlin"""",
                    """"compileJava", "compileKotlin", "compileTestKotlin""""
                )
        val wiring =
            Wiring(
                SPANS,
                listOf(WiringReader(builtIn.parsers).build("", StoredModel.read(moved)!!)),
                emptyList(),
                builtIn,
                { NO_SCRIPT },
            ) { Instant.EPOCH }
        val models = ModuleModels(SPANS, Duration.ZERO, Runnable::run, ::monotonic, InstantSource.system(), { emptyList() }) { wiring }
        file("app/build/out/debugUnitTest/META-INF/app.kotlin_module")
        file("app/build/jars/debug/classes.jar")
        file("app/build/jars/shared/fixtures.jar")
        file("lib/build/libs/lib.jar")
        file("plain/build/classes/kotlin/main/META-INF/plain.kotlin_module")
        file("plain/build/libs/plain.jar")
        file("plain/build/libs/plain-test-fixtures.jar")

        val android = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))
        val jvm = checkNotNull(models.compiled(worktree, "plain", "compileIntegrationTestKotlin"))

        assertThat(android.unsure)
            .containsExactly(
                "cannot tell whether the debug test fixtures of app are behind their sources, as no sync read what they are compiled from",
                "cannot tell whether the classes of lib are behind their sources, as no sync read what they are compiled from",
            )
        assertThat(jvm.unsure)
            .containsExactly(
                "cannot tell whether the test fixtures of plain are behind their sources, as no sync read what they are compiled from"
            )
    }

    @Test
    fun `lists class files in a markerless directory once per span and again outside a span`() {
        file("app/build/out/debugUnitTest/META-INF/app.kotlin_module")
        file("plain/build/classes/java/main/plain/Old.class", WRITTEN - 3_000)
        val oldest = { checkNotNull(models.compiled(worktree, "app", UNIT_TESTS)).built.single { it.set.module == "plain" }.oldest }

        val during =
            SPANS.open().use { span ->
                span.during {
                    val seen = oldest()
                    file("plain/build/classes/java/main/plain/Older.class", WRITTEN - 9_000)
                    models.reread(worktree, "app", "src/test", UNIT_TESTS)
                    listOf(seen, oldest())
                }
            }
        models.reread(worktree, "app", "src/test", UNIT_TESTS)

        assertThat(during).containsExactly(WRITTEN - 3_000, WRITTEN - 3_000)
        assertThat(oldest()).isEqualTo(WRITTEN - 9_000)
    }

    @Test
    fun `tracks inputs for classpath source sets whose files identify a single synced compile task`() {
        val classes = file("app/build/jars/debug/classes.jar", WRITTEN + 2_000)
        file("app/build/jars/debug/R.jar", WRITTEN + 1_000)
        file("app/build/jars/debugTestFixtures/fixtures.jar")
        file("lib/build/libs/lib.jar")
        file("plain/build/classes/kotlin/main/META-INF/plain.kotlin_module")
        root.resolve("plain/build/classes/java/main").createDirectories()

        val tests = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))
        val main = checkNotNull(models.compiled(worktree, "app", "compileDebugKotlin"))
        val made = tests.built.associate { it.set.named to it.inputs }

        assertThat(made)
            .containsExactly(
                "the debug classes of app",
                listOf(root.resolve("app/src/main")),
                "the debug test fixtures of app",
                listOf(root.resolve("app/src/testFixtures")),
                "the classes of lib",
                null,
                "the classes of plain",
                listOf(root.resolve("plain/src/main")),
            )
        assertThat(tests.inputs).containsExactly(Path.of("/elsewhere/generated"), root.resolve("app/src/test"))
        assertThat(tests.built.first().oldest).isEqualTo(classes.toFile().lastModified())
        assertThat(main.inputs).containsExactly(root.resolve("app/src/main"))
        assertThat(checkNotNull(models.compiled(worktree, "app", "compileDebugSoloTestKotlin")).inputs).isNull()
    }

    @Test
    fun `uses synced source set inputs for a classpath jar produced by that source set's jar task`() {
        file("plain/build/libs/plain.jar")
        file("plain/build/libs/plain-test-fixtures.jar")

        val suite = checkNotNull(models.compiled(worktree, "plain", "compileIntegrationTestKotlin"))

        assertThat(suite.built.associate { it.set.named to it.inputs })
            .containsExactly("the classes of plain", listOf(root.resolve("plain/src/main")), "the test fixtures of plain", null)
    }

    @Test
    fun `reports missing classes from another source set as unbuilt and names its compile task`() {
        root.resolve("app/src/test/kotlin").createDirectories()

        val given = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))

        assertThat(given.entries).containsExactly(Path.of("/sdk/android.jar"))
        assertThat(given.unbuilt.map { "${it.named} (${it.task})" })
            .containsExactly(
                "the debug classes of app (:app:compileDebugKotlin)",
                "the debug unit tests of app (:app:compileDebugUnitTestKotlin)",
                "the debug test fixtures of app (:app:compileDebugTestFixturesKotlin)",
                "the classes of lib (:lib:compileKotlin)",
                "the classes of plain (:plain:compileKotlin)",
            )
    }

    @Test
    fun `substitutes compiled classes for a missing project jar and preserves friend access`() {
        val classes = file("lib/build/classes/META-INF/lib.kotlin_module").parent.parent
        file("app/build/jars/debug/classes.jar")

        val given = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))

        assertThat(given.entries).contains(classes)
        assertThat(given.friends).doesNotContain(classes)
        assertThat(given.unbuilt.map { it.named }).doesNotContain("the classes of lib")
    }

    @Test
    fun `derives main and suite names from compile tasks and identifies the suite's source generator`() {
        val main = checkNotNull(models.compiled(worktree, "app", "compileDebugKotlin"))
        val suite = checkNotNull(models.compiled(worktree, "app", "compileDebugJourneyTestKotlin"))

        assertThat(main.unbuilt.map { "${it.named} (${it.task})" }).containsExactly("the debug classes of app (:app:compileDebugKotlin)")
        assertThat(main.test).isFalse()
        assertThat(main.generates).isNull()
        assertThat(suite.unbuilt.map { "${it.named} (${it.task})" })
            .containsExactly(
                "the debug classes of app (:app:compileDebugKotlin)",
                "the debugJourneyTest classes of app (:app:compileDebugJourneyTestJavaWithJavac)"
            )
        assertThat(suite.generates?.generated).isTrue()
    }

    @Test
    fun `omits the variant from the classpath name for a module without variants`() {
        val main = file("plain/build/classes/kotlin/main/Plain.class").parent

        val given = checkNotNull(models.compiled(worktree, "plain", "compileTestKotlin"))

        assertThat(given.variant).isEmpty()
        assertThat(given.android).isFalse()
        assertThat(given.entries).containsExactly(main)
        assertThat(given.unbuilt.map { "${it.named} (${it.task})" }).containsExactly("the unit tests of plain (:plain:compileTestKotlin)")
    }

    @Test
    fun `keeps missing checkout jars without project classes but drops missing directories`() {
        val fixtures = checkNotNull(models.compiled(worktree, "plain", "compileTestFixturesKotlin"))

        assertThat(fixtures.entries).containsExactly(root.resolve("plain/build/generated/R.jar"))
        assertThat(fixtures.facts.kind).isEqualTo(SourceKind.TEST_FIXTURES)
        assertThat(fixtures.unbuilt.map { "${it.named} (${it.task})" })
            .containsExactly("the classes of plain (:plain:compileKotlin)", "the test fixtures of plain (:plain:compileTestFixturesKotlin)")
    }

    @Test
    fun `reports the suite as unbuilt without a task if sync omitted its compile task`() {
        val solo = checkNotNull(models.compiled(worktree, "app", "compileDebugSoloTestKotlin"))

        assertThat(solo.unbuilt.map { "${it.named} (${it.task})" }).containsExactly("the debugSoloTest classes of app (null)")
    }

    @Test
    fun `an empty class directory counts as unbuilt when the task has sources`() {
        root.resolve("app/build/out/debug").createDirectories()
        file("app/src/main/code/app/A.kt")
        root.resolve("plain/build/classes/kotlin/main").createDirectories()
        file("plain/src/main/kotlin/plain/P.kt")

        val main = checkNotNull(models.compiled(worktree, "app", "compileDebugKotlin"))
        val tests = checkNotNull(models.compiled(worktree, "plain", "compileTestKotlin"))

        assertThat(main.entries).doesNotContain(root.resolve("app/build/out/debug"))
        assertThat(main.unbuilt.map { "${it.named} (${it.task})" }).containsExactly("the debug classes of app (:app:compileDebugKotlin)")
        assertThat(tests.entries).isEmpty()
        assertThat(tests.unbuilt.map { "${it.named} (${it.task})" })
            .containsExactly("the classes of plain (:plain:compileKotlin)", "the unit tests of plain (:plain:compileTestKotlin)")
    }

    @Test
    fun `a class directory counts as built if it has a class or the task has no sources in its language`() {
        val empty = root.resolve("app/build/out/debug").createDirectories()
        file("app/src/main/code/app/A.java")
        val partly = file("plain/build/classes/kotlin/main/plain/P.class").parent.parent
        file("plain/src/main/kotlin/plain/P.kt")
        file("plain/src/main/kotlin/plain/Q.kt")

        val main = checkNotNull(models.compiled(worktree, "app", "compileDebugKotlin"))
        val tests = checkNotNull(models.compiled(worktree, "plain", "compileTestKotlin"))

        assertThat(main.entries).contains(empty)
        assertThat(main.unbuilt).isEmpty()
        assertThat(tests.entries).containsExactly(partly)
        assertThat(tests.unbuilt.map { it.named }).containsExactly("the unit tests of plain")
    }

    @Test
    fun `returns no classpath if sync read none for the task`() {
        assertThat(models.compiled(worktree, "app", "compileDebugTestFixturesKotlin")).isNull()
        assertThat(models.compiled(worktree, "nowhere", UNIT_TESTS)).isNull()
    }

    @Test
    fun `classpath stamp stays the same until a jar is rewritten`() {
        val classes = file("app/build/jars/debug/classes.jar")
        val first = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))

        models.reread(worktree, "app", "src/test", UNIT_TESTS)
        val again = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))
        Files.setLastModifiedTime(classes, FileTime.fromMillis(WRITTEN + 5_000))
        models.reread(worktree, "app", "src/test", UNIT_TESTS)
        val rebuilt = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))

        assertThat(again.stamp).isEqualTo(first.stamp)
        assertThat(rebuilt.stamp).isNotEqualTo(first.stamp)
    }

    @Test
    fun `detects same-size checkout jar replacements with unchanged mtime and flags fresh jars as unsettled`() {
        val classes = file("app/build/jars/debug/classes.jar")
        val first = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))

        val before = first.classes.current()
        Files.move(file("app/build/jars/debug/classes.jar.new"), classes, StandardCopyOption.ATOMIC_MOVE)
        models.reread(worktree, "app", "src/test", UNIT_TESTS)
        val replaced = checkNotNull(models.compiled(worktree, "app", UNIT_TESTS))

        assertThat(first.classes.unsettled).isEqualTo(classes)
        assertThat(before).isTrue()
        assertThat(first.classes.changed()).isEqualTo(classes)
        assertThat(replaced.stamp).isNotEqualTo(first.stamp)
    }
}
