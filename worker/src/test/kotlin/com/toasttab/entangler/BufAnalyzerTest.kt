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
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Formatting
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Printed
import com.toasttab.entangler.analyzer.api.Processes
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.buf.BufAnalyzer
import com.toasttab.entangler.analyzer.spotless.SpotlessAnalyzer
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createFile
import kotlin.io.path.writeText

private val PROJECTS = listOf("service", "local", "schema")

private class SyncedProtobuf(
    directory: Path
) {
    val repository: ProtobufRepository by lazy { ProtobufRepository(directory.resolve("protobuf")) }
    val analyzer: BufAnalyzer by lazy { BufAnalyzer(repository.host) }
}

private lateinit var synced: SyncedProtobuf

private val repository: ProtobufRepository
    get() = synced.repository

private val analyzer: BufAnalyzer
    get() = synced.analyzer

private fun analysis(relPath: String, content: String, checkout: Worktree = repository.worktree): Verdict =
    assertInstanceOf(Plan.Run::class.java, analyzer.plan(repository.target(relPath, content, checkout))).body()

private fun findings(relPath: String, content: String): List<Finding> =
    analysis(relPath, content).also { assertWithMessage(it.note).that(it.outcome).isEqualTo(Outcome.OK) }.findings

private fun unformatted(name: String, message: String = "Item"): String =
    protobuf(name, message).replace("message $message {\n  string name = 1;\n}", "message  $message {   string name=1; }")

private const val PROTO_FILE = "app/item.proto"

private class Scripted(
    directory: Path,
    exe: Path,
    more: String,
    var git: (() -> Printed)? = null,
    ran: (List<String>) -> Printed
) {
    private val app = """{"path": ":app", "dir": "app", "sections": {"buf": {"dir": "app", "exe": "$exe"$more}}}"""
    private val engine = SyncedEngine(directory, """{"path": ":", "dir": ""}""", app)
    private val host =
        object : Host by engine.host {
            override val processes =
                object : Processes by engine.host.processes {
                    override fun run(command: List<String>, directory: Path, input: ByteArray, limit: Duration): Printed =
                        when {
                            command.first() != "git" -> ran(command)
                            else -> git?.invoke() ?: engine.host.processes.run(command, directory, input, limit)
                        }
                }
        }
    private val target = engine.target(PROTO_FILE, "syntax = \"proto3\";\n")
    val analyzer = BufAnalyzer(host)

    fun plan(): Plan =
        analyzer.plan(target)

    fun format(): Formatting =
        analyzer.format(target)
}

private fun ended(exit: Int, errors: String): Printed =
    Printed(exit, ByteArray(0), errors)

class BufAnalyzerTest(
    @param:TempDir private val temporary: Path
) {
    private val fetchedBuf: Path = temporary.resolve("buf.exe").createFile()

    @Test
    fun `if git cannot list builds, skips only protobuf files`() {
        val plans = unlisted(temporary, listOf("app/src/main/proto/item.proto", "app/src/main/kotlin/A.kt"), ::BufAnalyzer)

        assertThat(plans).containsExactly(UNLISTED, "NotApplicable").inOrder()
    }

    @Test
    fun `skips buf and suggests syncing if the Gradle-fetched executable or configured file is missing`() {
        val gone = Scripted(temporary.resolve("gone"), fetchedBuf.resolveSibling("gone.exe"), "") { ended(0, "") }.plan()
        val unconfigured = Scripted(temporary.resolve("unconfigured"), fetchedBuf, """, "config": "config/buf.yaml"""") { ended(0, "") }.plan()

        assertThat(assertInstanceOf(Plan.Skip::class.java, gone).reason).isEqualTo("the buf that Gradle fetched is gone: run bin/entangle sync")
        assertThat(assertInstanceOf(Plan.Skip::class.java, unconfigured).reason).isEqualTo("config/buf.yaml is gone: run bin/entangle sync")
    }

    @Test
    fun `fails the run and reports the reason if buf times out or exits with an error`() {
        val slow = Scripted(temporary.resolve("slow"), fetchedBuf, "") { ended(TIMED_OUT, "") }
        val broken = Scripted(temporary.resolve("broken"), fetchedBuf, "") { ended(1, "\nFailure: no .proto files were targeted\nmore\n") }
        val silent = Scripted(temporary.resolve("silent"), fetchedBuf, "") { ended(3, "") }

        val notes = listOf(slow, broken, silent).map { assertInstanceOf(Plan.Run::class.java, it.plan()).body() }

        assertThat(notes.map { it.outcome }.distinct()).containsExactly(Outcome.FAILED)
        assertThat(notes.map { it.note })
            .containsExactly(
                "buf lint could not run: buf did not finish in 60 s",
                "buf lint could not run: Failure: no .proto files were targeted",
                "buf lint could not run: exit 3",
            )
            .inOrder()
    }

    @Test
    fun `reports no result and caches nothing if git cannot list buf inputs`() {
        val listed = "git did not list the files buf reads with the file: git ls-files "
        val scripted = Scripted(temporary.resolve("scripted"), fetchedBuf, """, "format": true""") { ended(0, "") }
        val silences =
            listOf<() -> Printed>(
                { ended(TIMED_OUT, "") },
                { throw IOException("error=23, Too many open files in system") },
                { ended(128, "fatal: unable to read the index\n") },
            )

        val verdicts =
            silences.map {
                scripted.git = it
                assertInstanceOf(Plan.Run::class.java, scripted.plan()).body()
            }
        val formatting = assertInstanceOf(Formatting.Unable::class.java, scripted.format())
        scripted.git = null
        val answered = assertInstanceOf(Plan.Run::class.java, scripted.plan()).body()

        assertThat(verdicts.map { it.outcome }.distinct()).containsExactly(Outcome.FAILED)
        assertThat(verdicts.map { listOf(it.unsettled, it.unanswered, it.outrun) }.distinct()).containsExactly(listOf(true, true, false))
        assertThat(verdicts.map { it.note })
            .containsExactly(
                "${listed}had not ended after 10 seconds",
                "${listed}could not be started (error=23, Too many open files in system)",
                "${listed}failed with exit 128 (fatal: unable to read the index)",
            )
            .inOrder()
        assertThat(formatting.reason).isEqualTo("${listed}failed with exit 128 (fatal: unable to read the index)")
        assertThat(listOf(answered.outcome, answered.unanswered)).containsExactly(Outcome.OK, false).inOrder()
    }

    @Test
    fun `if buf lints but cannot format, the run fails and formatting reports the failure`() {
        val formats =
            Scripted(temporary.resolve("formats"), fetchedBuf, """, "format": true""") { command ->
                if ("format" in command) ended(TIMED_OUT, "") else ended(0, "")
            }

        val verdict = assertInstanceOf(Plan.Run::class.java, formats.plan()).body()
        val formatting = assertInstanceOf(Formatting.Unable::class.java, formats.format())

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo("buf format could not run: buf did not finish in 60 s")
        assertThat(formatting.reason).isEqualTo("buf could not format the file: buf did not finish in 60 s")
    }

    @Test
    fun `protobuf that follows the build's buf config passes in every buf setup`() {
        for (name in PROJECTS) {
            assertWithMessage(name).that(findings(repository.item(name), protobuf(name))).isEmpty()
        }
    }

    @Test
    fun `reports buf lint findings with buf's rule names and locations`() {
        for (name in PROJECTS) {
            val reported = findings(repository.item(name), protobuf(name).replace("message Item", "message item"))

            assertWithMessage(name)
                .that(reported)
                .containsExactly(Finding("buf", "MESSAGE_PASCAL_CASE", "Message name \"item\" should be PascalCase, such as \"Item\".", 5, 9))
        }
    }

    @Test
    fun `buf checks only protobuf in directories the build lints`() {
        assertThat(analyzer.plan(repository.target("$EXTRACTED/acme/shared/v1/shared.proto", protobuf("shared", "Shared"))))
            .isEqualTo(Plan.NotApplicable)
        assertThat(analyzer.plan(repository.target("service/build.gradle", "plugins {}\n"))).isEqualTo(Plan.NotApplicable)
        assertThat(analyzer.plan(repository.target("unbuilt/acme/unbuilt/v1/item.proto", protobuf("unbuilt")))).isEqualTo(Plan.NotApplicable)
    }

    @Test
    fun `reports buf's compile errors for invalid protobuf`() {
        val reported = findings(repository.item("schema"), protobuf("schema").replace("string name = 1;", "string name = 1"))

        assertThat(reported.map { it.rule }).containsExactly("COMPILE")
        assertThat(reported.single().line).isEqualTo(7)
    }

    @Test
    fun `resolves imports from dependency protobuf files extracted by the build`() {
        val importing =
            protobuf("service")
                .replace("message Item {\n", "import \"acme/shared/v1/shared.proto\";\n\nmessage Item {\n  acme.shared.v1.Shared shared = 2;\n")

        assertThat(findings(repository.item("service"), importing)).isEmpty()
    }

    @Test
    fun `ignores import failures when no worktree has extracted the dependency protobuf files`() {
        val importing =
            protobuf("local")
                .replace("message Item {\n", "import \"acme/shared/v1/shared.proto\";\n\nmessage Item {\n  acme.shared.v1.Shared shared = 2;\n")
        val degraded = analysis(repository.item("local"), importing)

        assertThat(degraded.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(degraded.findings).isEmpty()
        assertThat(degraded.note).startsWith("no worktree has built ")
        assertThat(degraded.note).contains("local/build/extracted-include-protos/main")
    }

    @Test
    fun `reports the first line buf would change when the build checks formatting with buf`() {
        for (name in listOf("local", "schema")) {
            val reported = findings(repository.item(name), unformatted(name))

            assertWithMessage(name)
                .that(reported)
                .containsExactly(
                    Finding("buf", "format", "buf would rewrite this file, starting at this line, which would read: message Item {", 5, 0)
                )
        }
    }

    @Test
    fun `when Spotless handles formatting, its buf step checks the supplied content instead of the disk file`() {
        val item = repository.item("service")
        val content = unformatted("service", "Other")
        val checked = assertInstanceOf(Plan.Run::class.java, SpotlessAnalyzer(repository.host).plan(repository.target(item, content))).body()

        assertThat(findings(item, content)).isEmpty()
        assertWithMessage(checked.note).that(checked.outcome).isEqualTo(Outcome.OK)
        assertThat(checked.findings)
            .containsExactly(
                Finding(
                    "spotless",
                    "format",
                    "Spotless's buf would rewrite this file, starting at this line, which would read: message Other {",
                    5,
                    0
                )
            )
    }

    @Test
    fun `Spotless's buf step leaves formatted content alone regardless of the file on disk`() {
        val linked = repository.linked(temporary.resolve("linked"))
        val item = repository.item("service")
        linked.root.resolve(item).writeText(unformatted("service", "Other"))
        val checked =
            assertInstanceOf(Plan.Run::class.java, SpotlessAnalyzer(repository.host).plan(repository.target(item, protobuf("service"), linked)))
                .body()

        assertWithMessage(checked.note).that(checked.outcome).isEqualTo(Outcome.OK)
        assertThat(checked.findings).isEmpty()
    }

    @Test
    fun `formats with buf when the build does and leaves formatting to Spotless otherwise`() {
        val service = repository.target(repository.item("service"), unformatted("service", "Other"))
        val formatted = analyzer.format(repository.target(repository.item("schema"), unformatted("schema")))
        val bySpotless = SpotlessAnalyzer(repository.host).format(service)

        assertThat(assertInstanceOf(Formatting.Done::class.java, formatted).content).isEqualTo(protobuf("schema"))
        assertThat(analyzer.format(service)).isEqualTo(Formatting.NotCovered)
        assertThat(assertInstanceOf(Formatting.Done::class.java, bySpotless).content).isEqualTo(protobuf("service", "Other"))
    }

    @Test
    fun `explains why buf could not format the content`() {
        val broken = analyzer.format(repository.target(repository.item("schema"), "syntax = \"proto3\";\nmessage {\n"))

        assertThat(assertInstanceOf(Formatting.Unable::class.java, broken).reason).startsWith("buf could not format the file: ")
    }

    @Test
    fun `doesn't pass protobuf that buf can lint but can't format`() {
        val buf = temporary.resolve("buf.sh")
        buf.writeText("#!/bin/sh\ncat > /dev/null\n[ \"${'$'}1\" = lint ] || { echo 'no formatter here' >&2; exit 1; }\n")
        val engine =
            SyncedEngine(
                temporary.resolve("engine"),
                """{"path": ":", "dir": "", "script": "build.gradle"}""",
                """{"path": ":app", "dir": "app", "script": "app/build.gradle", "sections": {"buf": {"dir": "app", "exe": "$buf", "format": true}}}"""
            )
        val plan = BufAnalyzer(engine.host).plan(engine.target("app/src/main/proto/item.proto", "syntax = \"proto3\";\n"))

        val verdict = assertInstanceOf(Plan.Run::class.java, plan).body()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).contains("no formatter here")
    }

    @Test
    fun `waits for sync when the buf config used to build the workspace changes`() {
        val linked = repository.linked(temporary.resolve("linked"))
        linked.root.resolve("local/buf.yaml").writeText(STANDARD_RULES.replace("STANDARD", "MINIMAL"))
        val plan = analyzer.plan(repository.target(repository.item("local"), protobuf("local"), linked))

        assertThat(assertInstanceOf(Plan.Skip::class.java, plan).reason).startsWith("local/buf.yaml changed since the build was synced")
    }

    @Test
    fun `with only the buf plugin, lint uses the checkout's current buf config`() {
        val linked = repository.linked(temporary.resolve("linked"))
        linked.root.resolve("schema/buf.yaml").writeText("version: v2\nlint:\n  use:\n    - MINIMAL\n")
        val lowercase = protobuf("schema").replace("message Item", "message item")

        assertThat(analysis(repository.item("schema"), lowercase, linked).findings).isEmpty()
        assertThat(findings(repository.item("schema"), lowercase).map { it.rule }).containsExactly("MESSAGE_PASCAL_CASE")
    }

    companion object {
        @JvmStatic
        @TempDir
        lateinit var shared: Path

        @JvmStatic
        @BeforeAll
        fun prepare() {
            synced = SyncedProtobuf(shared)
        }
    }
}
