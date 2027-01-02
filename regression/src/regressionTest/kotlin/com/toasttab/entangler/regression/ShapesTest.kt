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

package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.deleteTree
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.appendText
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val LIVE_PORT = "47912"
private const val SOURCES = "notes/src/main/code/com/example/todo/notes"
private const val SUITE = "notes/src/journeyTest/kotlin/com/example/todo/notes"
private const val FIXTURES = "notes/src/testFixtures/kotlin/com/example/todo/notes"
private const val NOTE_TEST = "notes/src/test/kotlin/com/example/todo/notes/NoteTest.kt"
private const val AGENDA_TEST = "agenda/src/test/kotlin/com/example/todo/agenda/AgendaTest.kt"
private const val FIXED_CLOCK = "clock/src/testFixtures/kotlin/com/example/todo/clock/FixedClock.kt"
private const val STRINGS = "notes/src/main/res/values/strings.xml"
private const val SCRIPT = "notes/build.gradle.kts"
private const val FIXTURES_MODEL = "notes/build/intermediates/test_fixtures_lint_model"
private const val MAIN_MODEL = "notes/build/intermediates/lint_model"
private const val TALLY = "tally/src/main/kotlin/com/example/todo/tally/Tally.kt"
private const val STREAK = "tally/src/main/kotlin/com/example/todo/tally/Streak.kt"
private const val FORMATTER = "app/src/main/kotlin/com/example/todo/TaskFormatter.kt"
private const val CORE_TASK = "core/src/main/kotlin/com/example/todo/core/Task.kt"
private const val SHOWN =
    "package com.example.todo\n\nimport com.example.todo.core.Task\n\n/** Shows a task. */\nclass Shown {\n" +
        "    /** The title of [task]. */\n    fun shown(task: Task): String = task.rawTitle()\n}\n"
private const val SHOWN_FIRST =
    "package com.example.todo\n\nimport com.example.todo.core.TodoList\n\n/** Shows the first task. */\nclass ShownFirst {\n" +
        "    /** The title of the first task of [list]. */\n    fun shown(list: TodoList): String = list.all().first().rawTitle()\n}\n"
private const val CORE_LABELS = "core/src/main/kotlin/com/example/todo/core/Labels.kt"
private const val LABELS = "package com.example.todo.core\n\n/** What a task with no title is shown as. */\nfun label(): String = \"untitled\"\n"
private const val LABELLED =
    "package com.example.todo\n\nimport com.example.todo.core.label\n\n/** Shows a label. */\nclass Labelled {\n" +
        "    /** The label of a task with no title. */\n    fun shown(): String = label()\n}\n"
private const val UNPASSED = "8:27 No value passed for parameter 'prefix'."
private const val MISMATCHED_FIRST = "8:41 Return type mismatch: expected 'String', actual 'Int'."
private const val EXTRAS = 100
private const val EXTRA = "core/src/main/kotlin/com/example/todo/core/extra"
private const val MISMATCHED = "8:37 Return type mismatch: expected 'String', actual 'Int'."
private const val AGENDA = "agenda/src/main/kotlin/com/example/todo/agenda/Agenda.kt"
private const val TODAY_USE = "agenda/src/test/kotlin/com/example/todo/agenda/TodayUse.kt"
private const val TODAY_USED =
    "package com.example.todo.agenda\n\nclass TodayUse {\n    fun due(agenda: Agenda): List<String> = agenda.today()\n}\n"
private const val MISMATCHED_TODAY =
    "1 compiler errors, first at 4:45 Return type mismatch: expected 'List<String>', actual 'Set<String>'."
private const val CLOCK_USE = "clock/src/test/kotlin/com/example/todo/clock/ClockUse.kt"
private const val CLOCK_USED = "package com.example.todo.clock\n\nclass ClockUse {\n    fun day(): Long = FixedClock.day\n}\n"
private const val MISMATCHED_DAY = "1 compiler errors, first at 4:23 Return type mismatch: expected 'Long', actual 'Int'."
private const val SAMPLE_NOTES = "notes/src/testFixtures/kotlin/com/example/todo/notes/SampleNotes.kt"
private const val UNINVOKED_SHORT = "24:37 Function invocation 'short()' expected."
private const val UNBUILT_CORE = "not built here: the classes of core (:core:compileKotlin builds them)."
private const val UNCHECKED_RELEASE =
    "not checked for release: the release classes of app are not built here (:app:compileReleaseKotlin builds them)"
private const val ISOLATED = "-Dorg.gradle.unsafe.isolated-projects=true"
private const val URGENCY = "agenda/src/main/kotlin/com/example/todo/agenda/Urgency.kt"
private const val SPOTLESS = "spotless"
private val SPOTLESS_CHECK = listOf(":agenda:spotlessCheck", "--offline", "-q")
private const val TYPED = "detekt-tr"
private const val DETEKT = "detekt"
private const val LONG_SCRIPT =
    "fun described(name: String) = \"a repository named \" + name + \" that the settings of more than one build of this checkout apply\"\n"
private const val STALL = "stall/src/main/kotlin/com/example/stall/Stall.kt"
private const val STALL_RESOURCES =
    "stall/build/intermediates/compile_r_class_jar/harborAudit/generateHarborAuditRFile/R.jar"
private const val LINT = "lint"
private const val OK = "OK"
private const val SKIPPED = "SKIPPED"
private const val RESCRIPTED = "a build script changed since the build was synced"

private lateinit var shapes: Shapes

@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class ShapesTest {
    private fun scratch(file: String, content: String, work: () -> Unit) {
        val written = shapes.worktree.resolve(file)
        written.writeText(content)
        try {
            work()
        } finally {
            written.deleteIfExists()
        }
    }

    private fun differences(file: String, project: String, task: String, lint: Boolean = false): List<String> =
        shapes.differences(shapes.assembled(file, lint), shapes.given(project, task))

    @Test
    @Order(1)
    fun `unit tests and test suites can compile against internal members of their module's test fixtures`() {
        val suite = "$SUITE/BlankNote.kt"

        val said = shapes.check(NOTE_TEST, suite)

        assertWithMessage(said.getValue(NOTE_TEST).getValue(TYPED).note).that(said.getValue(NOTE_TEST).getValue(TYPED).outcome).isEqualTo(OK)
        assertWithMessage(said.getValue(suite).getValue(TYPED).note).that(said.getValue(suite).getValue(TYPED).outcome).isEqualTo(OK)
    }

    @Test
    @Order(2)
    fun `unit tests in a JVM module compile against a dependency's test fixtures`() {
        val said = shapes.check(AGENDA_TEST).getValue(AGENDA_TEST).getValue(TYPED)

        assertWithMessage(said.note).that(said.outcome).isEqualTo(OK)
    }

    @Test
    @Order(3)
    fun `defers analysis and names the resource generation task for a string added since generation`() {
        val file = "$SOURCES/EmptyNotes.kt"
        val strings = shapes.worktree.resolve(STRINGS)
        val held = strings.readText()
        strings.writeText(held.replace("</resources>", "    <string name=\"notes_empty\">No notes</string>\n</resources>"))
        try {
            scratch(file, EMPTY_NOTES) {
                val said = shapes.check(file).getValue(file).getValue(TYPED)

                assertThat(said.outcome).isEqualTo("DEGRADED")
                assertThat(said.note)
                    .startsWith(
                        "not analyzed yet: the debug resource class of notes is behind $STRINGS, which declares notes_empty " +
                            "(:notes:generateDebugRFile generates it)"
                    )
                assertThat(said.findings).isEmpty()
            }
        } finally {
            strings.writeText(held)
        }
    }

    @Test
    @Order(4)
    fun `an unbuilt test suite resolves sources from another package in the suite`() {
        val file = "$SUITE/FirstNote.kt"

        val said = shapes.check(file).getValue(file).getValue(TYPED)

        assertWithMessage(said.note).that(said.outcome).isEqualTo(OK)
    }

    @Test
    @Order(5)
    fun `test suites resolve files in source directories configured by the build`() {
        val file = "$SUITE/SharedNote.kt"

        val said = shapes.check(file).getValue(file).getValue(TYPED)

        assertWithMessage(said.note).that(said.outcome).isEqualTo(OK)
    }

    @Test
    @Order(6)
    fun `reports the suite as unbuilt and names its build task when a test uses annotation processor output`() {
        val file = "$SUITE/GuidedNote.kt"

        val said = shapes.check(file).getValue(file).getValue(TYPED)

        assertThat(said.outcome).isEqualTo("DEGRADED")
        assertThat(said.note)
            .startsWith("not built here: the debugJourneyTest classes of notes (:notes:compileDebugJourneyTestJavaWithJavac builds them)")
        assertThat(said.findings).isEmpty()
    }

    @Test
    @Order(7)
    fun `lint flags calls to APIs restricted to another library group`() {
        val file = "$SOURCES/Recent.kt"

        val said = shapes.check(file).getValue(file).getValue(LINT)

        assertWithMessage(said.note).that(said.outcome).isEqualTo(OK)
        assertThat(said.findings).containsExactly("RestrictedApi", "RestrictedApi")
    }

    @Test
    @Order(8)
    fun `lint runs checks defined by a project in the build`() {
        val file = "$SOURCES/ShoutedNote.kt"
        scratch(file, SHOUTED_NOTE) {
            val said = shapes.check(file).getValue(file).getValue(LINT)

            assertWithMessage(said.note).that(said.outcome).isEqualTo(OK)
            assertThat(said.findings).containsExactly("TodoShout")
        }
    }

    @Test
    @Order(9)
    fun `reports findings unless the check lists module files, then names the check and lint task`() {
        val draft = "$SOURCES/DraftNote.kt"
        val index = "$SOURCES/NoteIndex.kt"
        scratch(draft, DRAFT_NOTE) {
            scratch(index, NOTE_INDEX) {
                val said = shapes.check(draft, index)
                val drafted = said.getValue(draft).getValue(LINT)
                val indexed = said.getValue(index).getValue(LINT)

                assertThat(drafted.outcome).isEqualTo(OK)
                assertThat(drafted.findings).containsExactly("TodoLoose")
                assertThat(drafted.note).isEmpty()
                assertThat(indexed.outcome).isEqualTo(OK)
                assertThat(indexed.findings).isEmpty()
                assertThat(indexed.note)
                    .isEqualTo(
                        "lint here has one of the module's files, so it could not check TodoCrowded, TodoLoose, whose checks list them; " +
                            ":notes:lintDebug checks them"
                    )
            }
        }
    }

    @Test
    @Order(10)
    fun `skips the old classpath after checkout changes the module build script`() {
        val file = "$SOURCES/Titles.kt"
        val root = shapes.worktree
        shapes.git(root, listOf("checkout", "--quiet", "-b", "closed"))
        try {
            root.resolve(SCRIPT).appendText("\nerror(\"the notes are closed\")\n")
            shapes.git(root, listOf("commit", "--quiet", "--all", "--message", "Close the notes"))
            shapes.git(root, listOf("checkout", "--quiet", "shapes"))
            shapes.git(root, listOf("checkout", "--quiet", "closed"))
            shapes.sync()

            val said = shapes.check(file).getValue(file)

            assertThat(listOf(LINT, TYPED).map { said.getValue(it).outcome }).containsExactly(SKIPPED, SKIPPED)
            assertThat(said.getValue(LINT).note).startsWith("$RESCRIPTED, and the sync of it failed at ")
            assertThat(said.getValue(TYPED).note).startsWith("$RESCRIPTED, and the sync of it failed at ")
        } finally {
            shapes.git(root, listOf("checkout", "--quiet", "--force", "shapes"))
            shapes.git(root, listOf("branch", "--quiet", "-D", "closed"))
            shapes.sync()
        }
    }

    @Test
    @Order(11)
    fun `lint adds the resource jar as a friend for Android library main sources`() {
        assertThat(differences("$SOURCES/Titles.kt", ":notes", "compileDebugKotlin", lint = true)).containsExactlyElementsIn(MAIN_DIFFERENCES)
    }

    @Test
    @Order(12)
    fun `lint lacks Gradle's stub resource and test fixture jars for Android library unit tests`() {
        assertThat(differences(NOTE_TEST, ":notes", "compileDebugUnitTestKotlin", lint = true)).containsExactlyElementsIn(UNIT_TEST_DIFFERENCES)
    }

    @Test
    @Order(13)
    fun `lint adds two jars and misses the Android library test fixture source root`() {
        assertThat(differences("$FIXTURES/DatedNotes.kt", ":notes", "compileDebugTestFixturesKotlin", lint = true))
            .containsExactlyElementsIn(FIXTURE_DIFFERENCES + UNLISTED_FIXTURES)
    }

    @Test
    @Order(14)
    fun `without a fixture model, lint finds the fixture sources but still adds two extra jars`() {
        val model = shapes.worktree.resolve(FIXTURES_MODEL)
        val aside = shapes.worktree.resolve("notes/build").resolve("aside").createDirectories().resolve("model")
        Files.move(model, aside)
        try {
            assertThat(differences("$FIXTURES/DatedNotes.kt", ":notes", "compileDebugTestFixturesKotlin", lint = true))
                .containsExactlyElementsIn(FIXTURE_DIFFERENCES)
        } finally {
            Files.move(aside, model)
        }
    }

    @Test
    @Order(15)
    fun `test suite lint classpath matches the Gradle compile task`() {
        assertThat(differences("$SUITE/FirstNote.kt", ":notes", "compileDebugJourneyTestKotlin", lint = true)).isEmpty()
    }

    @Test
    @Order(16)
    fun `the JVM unit test lint model matches the Gradle compile classpath`() {
        assertThat(differences(AGENDA_TEST, ":agenda", "compileTestKotlin", lint = true)).isEmpty()
    }

    @Test
    @Order(17)
    fun `the JVM test fixtures lint model matches the Gradle compile classpath`() {
        assertThat(
            differences(FIXED_CLOCK, ":clock", "compileTestFixturesKotlin", lint = true)
        ).containsExactlyElementsIn(JVM_FIXTURE_DIFFERENCES)
    }

    @Test
    @Order(18)
    fun `skips files unchanged since the Spotless ratchet commit just as the check task does`() {
        val said = shapes.check(URGENCY).getValue(URGENCY).getValue(SPOTLESS)

        assertThat(shapes.passes(SPOTLESS_CHECK)).isTrue()
        assertThat(said.outcome).isEqualTo(OK)
        assertThat(said.findings).isEmpty()
    }

    @Test
    @Order(19)
    fun `checks the whole file if it differs from the Spotless ratchet commit, except for suppressed lints`() {
        val written = shapes.worktree.resolve(URGENCY)
        val held = written.readText()
        written.writeText("$held\n/** How many days ahead the agenda looks. */\nconst val DAYS_AHEAD = 7\n")
        try {
            val said = shapes.check(URGENCY).getValue(URGENCY).getValue(SPOTLESS)

            assertThat(shapes.passes(SPOTLESS_CHECK)).isFalse()
            assertThat(said.outcome).isEqualTo(OK)
            assertThat(said.findings).containsExactly("format")
        } finally {
            written.writeText(held)
        }
    }

    @Test
    @Order(20)
    fun `reports suite compile errors after syncing a script that uses another project's test fixtures`() {
        val clocked = "$SUITE/ClockedNote.kt"
        val late = "$SUITE/LateNote.kt"
        val script = shapes.worktree.resolve(SCRIPT)
        val held = script.readText()
        script.writeText("$held\n")
        try {
            shapes.sync()
            scratch(late, LATE_NOTE) {
                val said = shapes.check(clocked, late)
                val compiled = said.getValue(clocked).getValue(TYPED)
                val mistaken = said.getValue(late).getValue(TYPED)

                assertWithMessage(compiled.note).that(compiled.outcome).isEqualTo(OK)
                assertThat(mistaken.note).isEqualTo("1 compiler errors, first at 5:1 Initializer type mismatch: expected 'Int', actual 'Long'.")
                assertWithMessage(mistaken.outcome).that(mistaken.findings).containsExactly("INITIALIZER_TYPE_MISMATCH")
            }
        } finally {
            script.writeText(held)
            shapes.sync()
        }
    }

    @Test
    @Order(21)
    fun `analyzes JVM files against the compile task's classpath without the lint plugin`() {
        val said = shapes.check(TALLY).getValue(TALLY).getValue(TYPED)

        assertWithMessage(said.note).that(said.outcome).isEqualTo(OK)
    }

    @Test
    @Order(22)
    fun `the synced classpath matches Gradle's entries and order for each project shape`() {
        val compiled =
            listOf(
                Triple("$SOURCES/Titles.kt", ":notes", "compileDebugKotlin"),
                Triple(NOTE_TEST, ":notes", "compileDebugUnitTestKotlin"),
                Triple("$FIXTURES/DatedNotes.kt", ":notes", "compileDebugTestFixturesKotlin"),
                Triple("$SUITE/ClockedNote.kt", ":notes", "compileDebugJourneyTestKotlin"),
                Triple(AGENDA_TEST, ":agenda", "compileTestKotlin"),
                Triple(FIXED_CLOCK, ":clock", "compileTestFixturesKotlin"),
                Triple(TALLY, ":tally", "compileKotlin"),
            )

        val differing = compiled.associate { (file, project, task) -> file to differences(file, project, task) }.filterValues { it.isNotEmpty() }
        val misplaced = compiled.mapNotNull { (file, project, task) -> shapes.misplaced(shapes.assembled(file), shapes.given(project, task)) }
        val unnamed = compiled.flatMap { (file, project, task) -> shapes.unnamed(shapes.assembled(file), shapes.given(project, task)) }

        assertThat(differing).isEmpty()
        assertThat(misplaced).isEmpty()
        assertThat(unnamed).isEmpty()
    }

    @Test
    @Order(23)
    fun `reports same-module imports as unbuilt while a build has emptied the module's class directory`() {
        val classes = shapes.worktree.resolve("tally/build/classes/kotlin/main")
        classes.createDirectories()
        try {
            val said = shapes.check(STREAK).getValue(STREAK).getValue(TYPED)

            assertThat(said.outcome).isEqualTo("DEGRADED")
            assertThat(said.note).isEqualTo("not built here: the classes of tally (:tally:compileKotlin builds them).")
            assertThat(said.findings).isEmpty()
        } finally {
            classes.deleteIfExists()
        }
    }

    @Test
    @Order(24)
    fun `skips compile errors for same-module imports when the variant's classes are unbuilt`() {
        val file = "$SOURCES/PinnedNote.kt"
        scratch(file, PINNED_NOTE) {
            val said = shapes.check(file).getValue(file).getValue(TYPED)

            assertThat(said.outcome).isEqualTo(OK)
            assertThat(said.note)
                .isEqualTo("not checked for release: the release classes of notes are not built here (:notes:compileReleaseKotlin builds them)")
            assertThat(said.findings).isEmpty()
        }
    }

    @Test
    @Order(25)
    fun `configures every project with Gradle project isolation enabled`() {
        assertThat(shapes.passes(listOf("tasks", "--all", "--offline", "-q", "--configuration-cache", ISOLATED))).isTrue()
    }

    @Test
    @Order(26)
    fun `an Android file uses a JVM dependency's missing jar once it is built`() {
        val outputs = listOf("core/build", "debugtools/build").map(shapes.worktree::resolve)
        val build = listOf(":core:jar", ":debugtools:jar", "--offline")
        val properties = shapes.worktree.resolve("gradle.properties")
        val held = properties.readText()
        val apart = { assembled: Assembled, given: Given ->
            shapes.differences(assembled, given) +
                listOfNotNull(shapes.misplaced(assembled, given)) +
                shapes.unnamed(assembled, given)
        }
        val unbuilt = shapes.check(FORMATTER).getValue(FORMATTER).getValue(TYPED)
        shapes.gradle(build)
        val given = shapes.given(":app", "compileDebugKotlin")
        val differing = apart(shapes.assembled(FORMATTER), given)
        val built = shapes.check(FORMATTER).getValue(FORMATTER).getValue(TYPED)
        outputs.forEach(::deleteTree)
        properties.writeText("$held\norg.gradle.unsafe.isolated-projects=true\n")
        try {
            shapes.sync()
            val isolated = shapes.check(FORMATTER).getValue(FORMATTER).getValue(TYPED)
            shapes.gradle(build)

            assertThat(listOf(unbuilt, built, isolated).map { it.outcome to it.note })
                .containsExactly("DEGRADED" to UNBUILT_CORE, OK to UNCHECKED_RELEASE, "DEGRADED" to UNBUILT_CORE)
                .inOrder()
            assertThat(differing).isEmpty()
            assertThat(apart(shapes.assembled(FORMATTER), given)).isEmpty()
        } finally {
            properties.writeText(held)
            shapes.sync()
        }
    }

    @Test
    @Order(27)
    fun `with both variants built, release flags debug-only uses even after a local dependency rebuild`() {
        val file = "app/src/main/kotlin/com/example/todo/Probing.kt"
        val task = shapes.worktree.resolve(CORE_TASK)
        val held = task.readText()
        shapes.gradle(listOf(":app:compileDebugKotlin", ":app:compileReleaseKotlin", "--offline"))
        task.writeText("$held\n/** The number of tasks nobody counts. */\nfun uncounted(): Int = 0\n")
        try {
            shapes.gradle(listOf(":core:jar", "--offline"))
            scratch(file, PROBING) {
                val built = shapes.check(file).getValue(file).getValue(TYPED)
                task.writeText(held)
                val rewritten = shapes.check(file).getValue(file).getValue(TYPED)

                assertThat(listOf(built.outcome, built.note)).containsExactly(OK, "").inOrder()
                assertThat(built.findings).containsExactly("UNRESOLVED_IMPORT", "UNRESOLVED_REFERENCE")
                assertThat(listOf(rewritten.outcome, rewritten.note))
                    .containsExactly(OK, "not checked for release: the classes of core were compiled before $CORE_TASK was written")
                    .inOrder()
                assertThat(rewritten.findings).isEmpty()
            }
        } finally {
            task.writeText(held)
        }
    }

    @Test
    @Order(28)
    fun `importing a package added since compilation blocks analysis and reports the stale directory and task`() {
        val file = "$SOURCES/Newest.kt"
        val added = "$SOURCES/fresh/Fresh.kt"
        shapes.worktree.resolve(added).parent.createDirectories()
        try {
            scratch(added, FRESH) {
                scratch(file, NEWEST) {
                    val said = shapes.check(file).getValue(file).getValue(TYPED)

                    assertThat(listOf(said.outcome, said.note.substringBefore(" Read as source")))
                        .containsExactly(
                            "DEGRADED",
                            "not analyzed yet: the debug classes of notes are behind $added, which declares Fresh, " +
                                "in notes/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes " +
                                "(:notes:compileDebugKotlin writes it)."
                        )
                        .inOrder()
                    assertThat(said.findings).isEmpty()
                }
            }
        } finally {
            shapes.worktree.resolve(added).parent.deleteIfExists()
        }
    }

    @Test
    @Order(29)
    fun `checks a module with flavors and build types using Gradle's detekt classpath for the built variant`() {
        val said = shapes.check(STALL).getValue(STALL).getValue(TYPED)
        val resolved = shapes.resolved(":stall", "detektHarborDebug")
        val compiled = shapes.given(":stall", "compileHarborDebugKotlin").libraries
        val own = shapes.worktree.resolve("stall/build")

        assertThat(listOf(said.outcome, said.note))
            .containsExactly(
                OK,
                "checked as :stall:detektHarborDebug does: what :stall:detektHarborAudit checks it against is not built here: " +
                    "$STALL_RESOURCES, which stall/src/main compiles against (:stall:generateHarborAuditRFile generates it); " +
                    "not checked for harborAudit, harborRelease, meadowAudit, meadowDebug, meadowRelease: " +
                    "the harborAudit classes of stall are not built here (:stall:compileHarborAuditKotlin builds them)"
            )
            .inOrder()
        assertThat(said.findings).isEmpty()
        assertThat(resolved).containsAtLeastElementsIn(compiled)
        assertThat((resolved - compiled.toSet()).filterNot { it.startsWith(own) }).isEmpty()
    }

    @Test
    @Order(30)
    fun `skips test lint when the main lint model is missing and names the task that generates it`() {
        val file = "$SUITE/FirstNote.kt"
        val model = shapes.worktree.resolve(MAIN_MODEL)
        val aside = shapes.worktree.resolve("notes/build").resolve("aside").createDirectories().resolve("model")
        Files.move(model, aside)
        try {
            val said = shapes.check(file).getValue(file).getValue(LINT)

            assertThat(listOf(said.outcome, said.note))
                .containsExactly(
                    SKIPPED,
                    "no worktree has built a lint model that covers notes/src/main, which notes/src/journeyTest is analyzed with as no " +
                        "lint model is written for it (:notes:generateDebugLintModel writes it)"
                )
                .inOrder()
            assertThat(said.findings).isEmpty()
        } finally {
            Files.move(aside, model)
        }
    }

    @Test
    @Order(31)
    fun `defers a JVM caller until the stale jar is rebuilt, then reports the compiler error`() {
        val file = "app/src/main/kotlin/com/example/todo/Shown.kt"
        val task = shapes.worktree.resolve(CORE_TASK)
        val held = task.readText()
        val build = listOf(":core:jar", "--offline")
        shapes.gradle(build)
        task.writeText(held.replace("fun rawTitle(): String = title", "fun rawTitle(): Int = title.length"))
        try {
            scratch(file, SHOWN) {
                val jar = { shapes.assembled(file).entries.filter { it.endsWith("core/build/libs/core.jar") } }
                val first = jar()
                val behind = shapes.check(file).getValue(file).getValue(TYPED)
                shapes.gradle(build)
                val rebuilt = jar()
                val built = shapes.check(file).getValue(file).getValue(TYPED)

                assertThat(first + rebuilt).hasSize(2)
                assertThat(listOf(behind.outcome, behind.note))
                    .containsExactly(
                        "DEGRADED",
                        "not analyzed yet: the classes of core are behind $CORE_TASK, in core/build/libs/core.jar (:core:jar writes it). " +
                            "Read as source, $CORE_TASK gives the file 1 compiler errors that it does not have against those classes, " +
                            "first at $MISMATCHED Check again once they are compiled."
                    )
                    .inOrder()
                assertThat(behind.findings).isEmpty()
                assertThat(
                    listOf(built.outcome, built.note.substringBefore(" A build"))
                ).containsExactly("DEGRADED", "1 compiler errors, first at $MISMATCHED").inOrder()
            }
        } finally {
            task.writeText(held)
        }
    }

    @Test
    @Order(32)
    fun `checking a new settings script resyncs the build and matches the root detekt task's analysis`() {
        val script = "tools/shared.settings.gradle.kts"
        shapes.worktree.resolve(script).parent.createDirectories()
        try {
            scratch(script, LONG_SCRIPT) {
                val checked = shapes.check(script).getValue(script).getValue(DETEKT)

                assertWithMessage(checked.note).that(checked.outcome).isEqualTo(OK)
                assertThat(checked.findings).containsExactly("MaxLineLength")
                assertThat(shapes.passes(listOf(":detekt"))).isFalse()
            }
        } finally {
            shapes.worktree.resolve(script).parent.deleteIfExists()
            shapes.sync()
        }
    }

    @Test
    @Order(33)
    fun `each analyzer covers every file its tasks read when check runs them`() {
        val read = shapes.inputs()
        val project = { input: Input -> input.task.substringBeforeLast(':') }
        val enforced = read.filter { it.checked && it.analyzer == DETEKT }.map(project).toSet()
        val inputs = read.filter { it.checked || (it.analyzer == DETEKT && project(it) !in enforced) }

        val said = shapes.check(*inputs.map { it.file }.distinct().toTypedArray())
        val silent =
            inputs
                .filter { it.analyzer !in said.getValue(it.file) }
                .map { "${it.analyzer} says nothing of ${it.file}, which ${it.task} reads" }
                .distinct()

        assertThat(inputs.map { it.analyzer }.distinct()).containsExactly(DETEKT, TYPED, LINT, "spotless")
        assertThat(silent).isEmpty()
    }

    companion object {
        @JvmStatic
        @TempDir
        lateinit var shared: Path

        @JvmStatic
        @BeforeAll
        fun prepare() {
            shapes = Shapes(shared, Installation.current(), System.getenv(), System.getProperty("user.home"))
            val environment = System.getenv()
            val port = environment["ENTANGLER_PORT"]
            check(port != null && port != LIVE_PORT) { "the regression suite runs a worker on a port of its own: run it through Gradle" }
            val lacking = lackingSdk(environment, System.getProperty("user.home"))
            if (environment["CI"].isNullOrEmpty()) {
                assumeTrue(lacking == null) { "skipped, because this machine lacks what the cases need: $lacking" }
            }
            check(lacking == null) { "this machine lacks what the cases need: $lacking" }
            shapes.prepare()
        }

        @JvmStatic
        @AfterAll
        fun stop() {
            shapes.stop()
        }
    }

    @Test
    @Order(34)
    fun `defers calls to a changed JVM function on an inferred type when edits exceed the source limit`() {
        val file = "app/src/main/kotlin/com/example/todo/ShownFirst.kt"
        val task = shapes.worktree.resolve(CORE_TASK)
        val held = task.readText()
        val extra = shapes.worktree.resolve(EXTRA)
        val build = listOf(":core:jar", "--offline")
        shapes.gradle(build)
        task.writeText(held.replace("fun rawTitle(): String = title", "fun rawTitle(): Int = title.length"))
        val written = Files.getLastModifiedTime(task).toMillis()
        extra.createDirectories()
        repeat(EXTRAS) { number ->
            val added = extra.resolve("Extra$number.kt")
            added.writeText("package com.example.todo.core.extra\n\n/** The number $number. */\nfun extra$number(): Int = $number\n")
            Files.setLastModifiedTime(added, FileTime.fromMillis(written + 1_000 + number))
        }
        try {
            scratch(file, SHOWN_FIRST) {
                shapes.assembled(file)
                val behind = shapes.check(file).getValue(file).getValue(TYPED)
                shapes.gradle(build)
                shapes.assembled(file)
                val built = shapes.check(file).getValue(file).getValue(TYPED)

                assertThat(behind.outcome).isEqualTo("DEGRADED")
                assertThat(behind.note)
                    .startsWith(
                        "not analyzed yet: the classes of core are behind $EXTRA/Extra${EXTRAS - 1}.kt, " +
                            "in core/build/libs/core.jar (:core:jar writes it). "
                    )
                assertThat(behind.note)
                    .endsWith(
                        "kept from their classes and read beside 1 of them as source, the file has 1 compiler errors, " +
                            "first at $MISMATCHED_FIRST Check again once they are compiled."
                    )
                assertThat(behind.findings).isEmpty()
                assertThat(
                    listOf(built.outcome, built.note.substringBefore(" A build"))
                ).containsExactly("DEGRADED", "1 compiler errors, first at $MISMATCHED_FIRST").inOrder()
            }
        } finally {
            task.writeText(held)
            deleteTree(extra)
        }
    }

    @Test
    @Order(35)
    fun `defers calls to changed top-level JVM functions just like member calls while the jar is stale`() {
        val file = "app/src/main/kotlin/com/example/todo/Labelled.kt"
        val labels = shapes.worktree.resolve(CORE_LABELS)
        val build = listOf(":core:jar", "--offline")
        labels.writeText(LABELS)
        try {
            shapes.gradle(build)
            labels.writeText(LABELS.replace("fun label(): String = \"untitled\"", "fun label(prefix: String): String = prefix"))
            scratch(file, LABELLED) {
                shapes.assembled(file)
                val behind = shapes.check(file).getValue(file).getValue(TYPED)
                shapes.gradle(build)
                shapes.assembled(file)
                val built = shapes.check(file).getValue(file).getValue(TYPED)

                assertThat(listOf(behind.outcome, behind.note))
                    .containsExactly(
                        "DEGRADED",
                        "not analyzed yet: the classes of core are behind $CORE_LABELS, in core/build/libs/core.jar (:core:jar writes it). " +
                            "Read as source, $CORE_LABELS gives the file 1 compiler errors that it does not have against those classes, " +
                            "first at $UNPASSED Check again once they are compiled."
                    )
                    .inOrder()
                assertThat(behind.findings).isEmpty()
                assertThat(
                    listOf(built.outcome, built.note.substringBefore(" A build"))
                ).containsExactly("DEGRADED", "1 compiler errors, first at $UNPASSED").inOrder()
            }
        } finally {
            labels.deleteIfExists()
            shapes.gradle(build)
        }
    }

    private fun told(file: String): List<Any> {
        shapes.assembled(file)
        val said = shapes.check(file).getValue(file).getValue(TYPED)
        return listOf(said.outcome, said.note, said.findings)
    }

    @Test
    @Order(36)
    fun `reports the same unit test errors before and after rebuilding the module's changed main source`() {
        val agenda = shapes.worktree.resolve(AGENDA)
        val held = agenda.readText()
        val build = listOf(":agenda:compileKotlin", "--offline")
        shapes.gradle(build)
        agenda.writeText(
            held.replace(
                "fun today(): List<String> =\n        due[clock.today()].orEmpty()",
                "fun today(): Set<String> =\n        due[clock.today()].orEmpty().toSet()"
            )
        )
        try {
            scratch(TODAY_USE, TODAY_USED) {
                val beside = told(TODAY_USE)
                shapes.gradle(build)
                val built = told(TODAY_USE)

                assertThat(beside).containsExactly("DEGRADED", MISMATCHED_TODAY, listOf("RETURN_TYPE_MISMATCH")).inOrder()
                assertThat(built).isEqualTo(beside)
            }
        } finally {
            agenda.writeText(held)
            shapes.gradle(build)
        }
    }

    @Test
    @Order(37)
    fun `reports the same unit test errors before and after rebuilding the module's changed test fixture`() {
        val fixture = shapes.worktree.resolve(FIXED_CLOCK)
        val held = fixture.readText()
        val build = listOf(":clock:compileTestFixturesKotlin", ":clock:testFixturesJar", "--offline")
        shapes.worktree.resolve(CLOCK_USE).parent.createDirectories()
        try {
            scratch(CLOCK_USE, CLOCK_USED) {
                shapes.gradle(build)
                shapes.sync()
                val clean = told(CLOCK_USE)
                fixture.writeText(held.replace("var day: Long = 0", "var day: Int = 0").replace("        day\n", "        day.toLong()\n"))
                val beside = told(CLOCK_USE)
                shapes.gradle(build)
                val built = told(CLOCK_USE)

                assertThat(clean).containsExactly(OK, "", emptyList<String>()).inOrder()
                assertThat(beside).containsExactly("DEGRADED", MISMATCHED_DAY, listOf("RETURN_TYPE_MISMATCH")).inOrder()
                assertThat(built).isEqualTo(beside)
            }
        } finally {
            fixture.writeText(held)
            deleteTree(shapes.worktree.resolve("clock/src/test"))
            shapes.gradle(build)
            shapes.sync()
        }
    }

    @Test
    @Order(38)
    fun `defers a unit test if a changed fixture compiles against a jar missing from the test`() {
        val fixture = shapes.worktree.resolve(SAMPLE_NOTES)
        val held = fixture.readText()
        fixture.writeText(held.replace("val short = Note(\"buy more milk\")", "fun short(): Note = Note(\"buy more milk\")"))
        try {
            val beside = told(NOTE_TEST)

            assertThat(beside[0]).isEqualTo("DEGRADED")
            assertThat(beside[1] as String).startsWith("not analyzed yet: the debug test fixtures of notes are behind $SAMPLE_NOTES, in ")
            assertThat(beside[1] as String)
                .endsWith(
                    "Read as source, $SAMPLE_NOTES gives the file 1 compiler errors that it does not have against those classes, " +
                        "first at $UNINVOKED_SHORT Check again once they are compiled."
                )
        } finally {
            fixture.writeText(held)
        }
    }
}

private const val FIXTURES_JAR =
    "notes/build/intermediates/compile_library_classes_jar/debugTestFixtures/bundleLibCompileToJarDebugTestFixtures/testFixtures-classes.jar"

private val MAIN_DIFFERENCES =
    listOf(
        "the worker takes notes/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar for a friend, " +
            "which Gradle does not name"
    )
private val UNIT_TEST_DIFFERENCES =
    listOf(
        "Gradle gives the compiler " +
            "notes/build/intermediates/compile_and_runtime_r_class_jar/debugUnitTest/generateDebugUnitTestStubRFile/R.jar, " +
            "which the worker's classpath lacks",
        "Gradle gives the compiler $FIXTURES_JAR, which the worker's classpath lacks",
        "Gradle names $FIXTURES_JAR a friend, which the worker does not",
    )
private val FIXTURE_DIFFERENCES =
    listOf(
        "the worker's classpath has core-common-2.2.0.jar, which Gradle does not give the compiler",
        "the worker's classpath has annotation-1.1.0.jar, which Gradle does not give the compiler",
    )
private val UNLISTED_FIXTURES =
    listOf("Gradle compiles the files of $FIXTURES, which is under none of the worker's source directories")
private val JVM_FIXTURE_DIFFERENCES =
    listOf("Gradle compiles into clock/build/classes/kotlin/testFixtures, which is not on the worker's classpath")

private val EMPTY_NOTES =
    """
    package com.example.todo.notes

    import android.content.Context

    /** What is shown when there are no notes. */
    fun empty(context: Context): String =
        context.getString(R.string.notes_empty)

    """.trimIndent()

private val LATE_NOTE =
    """
    package com.example.todo.notes

    import com.example.todo.clock.FixedClock

    /** How many days late a note is. */
    val late: Int = FixedClock.today()

    """.trimIndent()

private val PROBING =
    """
    package com.example.todo

    import com.example.todo.debugtools.Probe

    /** The name of the build the app runs as. */
    fun probed(): String = Probe.NAME
    """.trimIndent() + "\n"

private val FRESH =
    """
    package com.example.todo.notes.fresh

    /** A mark made today. */
    class Fresh(
        val day: Int
    )

    """.trimIndent()

private val NEWEST =
    """
    package com.example.todo.notes

    import com.example.todo.notes.fresh.Fresh

    /** The mark made last. */
    class Newest(
        val mark: Fresh
    )

    """.trimIndent()

private val PINNED_NOTE =
    """
    package com.example.todo.notes

    import com.example.todo.notes.marks.Pin

    /** A note kept at the top of the list. */
    class PinnedNote(
        val note: Note,
        val pin: Pin
    )

    """.trimIndent()

private val SHOUTED_NOTE =
    """
    package com.example.todo.notes

    /** A note that cannot wait. */
    val urgent = Note("pay the rent!!!")

    """.trimIndent()

private val DRAFT_NOTE =
    """
    package com.example.todo.notes

    /** A note still being written. */
    class DraftNote

    """.trimIndent()

private val NOTE_INDEX =
    """
    package com.example.todo.notes

    /** Where the notes are found by their words. */
    class NoteIndex

    """.trimIndent()
