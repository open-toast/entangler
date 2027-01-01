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

package com.toasttab.entangler.analyzer.buf

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Checkout
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Formatting
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Printed
import com.toasttab.entangler.analyzer.api.SHOWN_LENGTH
import com.toasttab.entangler.analyzer.api.Synced
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.Unanswered
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.answered
import com.toasttab.entangler.analyzer.api.formatting
import com.toasttab.entangler.analyzer.api.gitReads
import com.toasttab.entangler.analyzer.api.rewritten
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.analyzer.api.unanswered
import com.toasttab.entangler.analyzer.api.unlisted
import com.toasttab.entangler.analyzer.api.within
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.readBytes
import kotlin.io.path.relativeTo

internal class BufAnalyzer(
    private val host: Host
) : Analyzer {
    private class Entry(
        val name: String,
        val file: Path
    )

    private class Setup(
        val exe: Path,
        val workspace: String?,
        val entries: List<Entry>,
        val name: String,
        val arguments: List<String>,
        val formats: Boolean,
        val unbuilt: List<String>,
        val fingerprint: String
    )

    override val id = BUF
    override val cost = COST
    override val rank = RANK
    override val standIn = BufStandIn
    override val tooling = BufTooling
    private val listings = host.fresh<Pair<Path, Boolean>, List<Path>>()

    override fun plan(target: Target): Plan =
        try {
            val setup = prepare(target) { return it }
            Plan.Run(setup.fingerprint, null) { check(setup, target.content) }
        } catch (silent: Unanswered) {
            unanswered(UNANSWERED.format(silent.why))
        }

    override fun reads(target: Target, changed: String): Boolean {
        val wiring = host.build.wiring(target.checkout)
        if (wiring.reads(target.relPath, changed)) {
            return true
        }
        val (buf, holder) = wiring.buf(target.relPath) ?: return false
        val root = target.checkout.root
        val held = if (buf.workspace == null) listOf(holder) else buf.modules.map { it.dir }
        val listed = changed.endsWith(".$PROTO") || changed.substringAfterLast('/') in BUF_SETTINGS
        return gitReads(changed) ||
            changed in held ||
            (listed && within(root, changed, held)) ||
            within(root, changed, listOfNotNull(buf.exe, buf.config))
    }

    override fun format(target: Target): Formatting =
        try {
            reformatted(target)
        } catch (silent: Unanswered) {
            Formatting.Unable(UNANSWERED.format(silent.why))
        }

    private fun reformatted(target: Target): Formatting {
        val setup = prepare(target) { return it.formatting() }
        if (!setup.formats) {
            return Formatting.NotCovered
        }
        val ran = formatted(setup, target.content)
        return if (ran.exit == 0) {
            Formatting.Done(ran.output.toString(Charsets.UTF_8), emptyList())
        } else {
            Formatting.Unable("buf could not format the file: ${said(ran)}")
        }
    }

    private fun check(setup: Setup, content: String): Verdict {
        val ran = run(setup.exe, listOf("lint", ARCHIVE, "--path", setup.name, "--error-format=json") + setup.arguments, archive(setup, content))
        if (ran.exit != 0 && ran.exit != VIOLATIONS) {
            return Verdict(Outcome.FAILED, emptyList(), "buf lint could not run: ${said(ran)}")
        }
        val reported =
            ran.output
                .toString(Charsets.UTF_8)
                .lineSequence()
                .mapNotNull(::violation)
                .filter { it.path == setup.name }
                .map {
                    Finding(id, it.type, it.message, it.startLine, it.startColumn)
                }
                .toList()
        val uncompiled = reported.any { it.rule == COMPILE }
        if (uncompiled && setup.unbuilt.isNotEmpty()) {
            return Verdict(
                Outcome.DEGRADED,
                emptyList(),
                "no worktree has built ${setup.unbuilt.joinToString(
                    ", "
                )}, so what the file imports from there is missing: build the module once"
            )
        }
        if (!setup.formats || uncompiled) {
            return Verdict(Outcome.OK, reported)
        }
        val rewrite = formatted(setup, content)
        if (rewrite.exit != 0) {
            return Verdict(Outcome.FAILED, emptyList(), "buf format could not run: ${said(rewrite)}")
        }
        return Verdict(Outcome.OK, reported + listOfNotNull(rewritten(id, "buf", content, rewrite.output.toString(Charsets.UTF_8))))
    }

    private fun formatted(setup: Setup, content: String): Printed {
        val alone = setup.name.substringAfterLast('/')
        return run(setup.exe, listOf("format", ARCHIVE), zip(listOf(alone to content.toByteArray())))
    }

    private inline fun prepare(target: Target, otherwise: (Plan) -> Nothing): Setup {
        val checkout = target.checkout
        val root = checkout.root
        if (target.relPath.endsWith(".$PROTO")) {
            host.unlisted(checkout)?.let(otherwise)
        }
        val (buf, holder) = host.build.wiring(checkout).buf(target.relPath) ?: otherwise(Plan.NotApplicable)
        buf.unable?.let { otherwise(Plan.Skip("sync", "the last sync could not read how the build runs buf: $it")) }
        val exe =
            buf.exe?.let(Path::of)?.takeIf(host.files::exists)
                ?: otherwise(Plan.Skip("exe", "the buf that Gradle fetched is gone: run bin/entangle sync", sync = true))
        val config = buf.config?.let(root::resolve)
        val inside = target.relPath.removePrefix("$holder/")
        val workspace = buf.workspace
        if (workspace != null && config != null && !buf.config.startsWith('/') && host.files.identity(listOf(config)) != buf.configHash) {
            otherwise(
                Plan.Skip(
                    "config",
                    "${buf.config} changed since the build was synced, and the workspace the build makes holds it: run bin/entangle sync",
                    sync = true,
                )
            )
        }
        val unbuilt = mutableListOf<String>()
        val entries = mutableListOf<Entry>()
        val name: String
        val arguments: List<String>
        if (workspace != null) {
            for (module in buf.modules) {
                val place = place(checkout, module.dir)
                if (place == null) {
                    if (isBuilt(module.dir)) {
                        unbuilt += module.dir
                    }
                    continue
                }
                entries +=
                    files(place, tracked = false).map { Entry("${module.name}/${it.relativeTo(place).invariantSeparatorsPathString}", it) }
            }
            name = "${buf.modules.first { it.dir == holder }.name}/$inside"
            arguments = emptyList()
        } else {
            val place = root.resolve(holder)
            entries += files(place, tracked = true).map { Entry(it.relativeTo(place).invariantSeparatorsPathString, it) }
            name = inside
            arguments =
                if (buf.workspaceFile || config == null) {
                    emptyList()
                } else {
                    listOf(
                        "--config",
                        host.files.text(config)?.let(::withoutComments)
                            ?: otherwise(Plan.Skip("config", "${buf.config} is gone: run bin/entangle sync", sync = true))
                    )
                }
        }
        val others = entries.filter { it.name != name }
        val parts =
            listOf(
                host.files.stamp(exe),
                sha256(workspace.orEmpty()),
                sha256(arguments.joinToString("\n")),
                buf.formats.toString(),
                unbuilt.joinToString(","),
                sha256(others.joinToString("\n") { it.name }),
                host.files.identity(others.map { it.file }),
            )
        val fingerprint = parts.joinToString("#")
        return Setup(exe, workspace, others, name, arguments, buf.formats, unbuilt, fingerprint)
    }

    private fun place(checkout: Checkout, relPath: String): Path? =
        (if (isBuilt(relPath)) host.build.built(checkout, relPath) else checkout.root.resolve(relPath))?.takeIf { it.isDirectory() }

    private fun isBuilt(relPath: String): Boolean =
        relPath.split('/').contains(BUILD)

    private fun files(directory: Path, tracked: Boolean): List<Path> =
        listings.get(directory to tracked) { _ ->
            if (tracked) {
                val wanted = listOf("*.$PROTO") + BUF_SETTINGS.flatMap { listOf(it, "*/$it") }
                host.processes
                    .answered(directory, listOf("ls-files", "--cached", "--others", "--exclude-standard", "--") + wanted)
                    .orEmpty()
                    .lineSequence()
                    .filter(String::isNotEmpty)
                    .map(directory::resolve)
                    .filter(Files::isRegularFile)
                    .sorted()
                    .toList()
            } else {
                Files.walk(directory).use { walk -> walk.filter { it.extension == PROTO && Files.isRegularFile(it) }.sorted().toList() }
            }
        }

    private fun archive(setup: Setup, content: String): ByteArray =
        zip(
            listOfNotNull(setup.workspace?.let { WORKSPACE to it.toByteArray() }) +
                setup.entries.map { it.name to it.file.readBytes() } +
                (setup.name to content.toByteArray())
        )

    private fun zip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION)
            for ((name, held) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(held)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun run(exe: Path, arguments: List<String>, input: ByteArray): Printed {
        if (!Files.isExecutable(exe)) {
            exe.toFile().setExecutable(true)
        }
        return host.processes.run(listOf(exe.toString()) + arguments, host.scratch.temporary, input, LIMIT)
    }

    private fun withoutComments(config: String): String =
        config.lineSequence().filterNot(COMMENT::matches).joinToString("\n")

    private fun said(ran: Printed): String =
        if (ran.exit == TIMED_OUT) {
            "buf did not finish in ${LIMIT.toSeconds()} s"
        } else {
            ran.errors.lineSequence().firstOrNull { it.isNotBlank() }?.take(SHOWN_LENGTH) ?: "exit ${ran.exit}"
        }
}

internal const val BUF = "buf"
private const val UNANSWERED = "git did not list the files buf reads with the file: %s"
private const val COST = 20
private const val RANK = 60

internal val BUF_SETTINGS = listOf("buf.yaml", "buf.work.yaml", "buf.lock")
private const val ARCHIVE = "-#format=zip"
private const val WORKSPACE = "buf.yaml"
private const val PROTO = "proto"
private const val BUILD = "build"
private const val COMPILE = "COMPILE"
private const val VIOLATIONS = 100
private val LIMIT = Duration.ofSeconds(60)
private val COMMENT = Regex("( ?)#.*")

internal fun Synced.buf(relPath: String): Pair<BufWiring, String>? =
    nearest(relPath) { project -> project.buf?.let { buf -> buf.holder(relPath)?.let { buf to it } } }

@Serializable
private class Violation @SkippedByGeneratedSerializer constructor() {
    val path: String? = null
    val type: String = ""
    val message: String = ""

    @SerialName("start_line")
    val startLine: Int = 0

    @SerialName("start_column")
    val startColumn: Int = 0
}

private fun violation(line: String): Violation? =
    try {
        VIOLATIONS_PRINTED.decodeFromString<Violation>(line)
    } catch (_: SerializationException) {
        null
    }

private val VIOLATIONS_PRINTED =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
    }
