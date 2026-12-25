package com.toasttab.entangler.engine

import com.toasttab.entangler.FRESH
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.int
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.sha256
import com.toasttab.entangler.str
import com.toasttab.entangler.workspace.BUF
import com.toasttab.entangler.workspace.BUF_SETTINGS
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.git
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.relativeTo

internal class BufAnalyzer(
    private val host: Host
) : Analyzer {
    private sealed interface Prepared

    private class Entry(
        val name: String,
        val file: Path?,
        val text: String?
    )

    private class Setup(
        val exe: Path,
        val entries: List<Entry>,
        val name: String,
        val arguments: List<String>,
        val formats: Boolean,
        val unbuilt: List<String>,
        val fingerprint: String
    ) : Prepared

    private class Unable(
        val plan: Plan
    ) : Prepared

    private class Ran(
        val exit: Int,
        val output: String,
        val errors: String
    )

    override val id = BUF
    private val listings = Fresh<Pair<Path, Boolean>, List<Path>>(FRESH)

    override fun plan(target: Target): Plan {
        val setup =
            when (val prepared = prepare(target)) {
                is Unable -> return prepared.plan
                is Setup -> prepared
            }
        return Plan.Run(setup.fingerprint, null, null) { timed { check(setup, target.content) } }
    }

    fun format(target: Target): Formatting {
        val setup =
            when (val prepared = prepare(target)) {
                is Unable -> return (prepared.plan as? Plan.Skip)?.let { Formatting.Unable(it.reason) } ?: Formatting.NotCovered
                is Setup -> prepared
            }
        if (!setup.formats) {
            return Formatting.NotCovered
        }
        val ran = formatted(setup, target.content)
        return if (ran.exit == 0) Formatting.Done(ran.output, emptyList()) else Formatting.Unable("buf could not format the file: ${said(ran)}")
    }

    private fun check(setup: Setup, content: String): Verdict {
        val ran = run(setup.exe, listOf("lint", ARCHIVE, "--path", setup.name, "--error-format=json") + setup.arguments, archive(setup, content))
        if (ran.exit != 0 && ran.exit != VIOLATIONS) {
            return Verdict(Outcome.FAILED, emptyList(), "buf lint could not run: ${said(ran)}")
        }
        val reported =
            ran.output.lineSequence().mapNotNull(::parseObject).filter { it.str("path") == setup.name }.map {
                Finding(id, it.str("type").orEmpty(), it.str("message").orEmpty(), it.int("start_line") ?: 0, it.int("start_column") ?: 0)
            }.toList()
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
        val unformatted =
            if (setup.formats && !uncompiled) {
                formatted(setup, content).takeIf { it.exit == 0 }?.let { rewritten(id, "buf", content, it.output) }
            } else {
                null
            }
        return Verdict(Outcome.OK, reported + listOfNotNull(unformatted))
    }

    private fun formatted(setup: Setup, content: String): Ran {
        val alone = setup.name.substringAfterLast('/')
        return run(setup.exe, listOf("format", ARCHIVE), zip(listOf(alone to content.toByteArray())))
    }

    private fun prepare(target: Target): Prepared {
        val worktree = target.worktree
        val root = worktree.root
        val buf = host.wirings.of(worktree).buf(target.relPath) ?: return Unable(Plan.NotApplicable)
        buf.unable?.let { return skip("sync", "the last sync could not read how the build runs buf: $it") }
        val exe =
            buf.exe?.let(Path::of)?.takeIf(host.disk::exists) ?: return skip("exe", "the buf that Gradle fetched is gone: run bin/entangle sync")
        val config = buf.config?.let { if (it.startsWith('/')) Path.of(it) else root.resolve(it) }
        val holder = buf.holder(target.relPath) ?: return Unable(Plan.NotApplicable)
        val inside = if (holder.isEmpty()) target.relPath else target.relPath.removePrefix("$holder/")
        val workspace = buf.workspace
        if (workspace != null && config != null && !buf.config.startsWith('/') && host.disk.identity(listOf(config)) != buf.configHash) {
            return skip(
                "config",
                "${buf.config} changed since the build was synced, and the workspace the build makes holds it: run bin/entangle sync"
            )
        }
        val unbuilt = mutableListOf<String>()
        val entries = mutableListOf<Entry>()
        val name: String
        val arguments: List<String>
        if (workspace != null) {
            entries += Entry(WORKSPACE, null, workspace)
            for (module in buf.modules) {
                val place = place(worktree, module.dir)
                if (place == null) {
                    if (isBuilt(module.dir)) {
                        unbuilt += module.dir
                    }
                    continue
                }
                entries +=
                    files(place, tracked = false).map { Entry("${module.name}/${it.relativeTo(place).invariantSeparatorsPathString}", it, null) }
            }
            name = "${buf.modules.first { it.dir == holder }.name}/$inside"
            arguments = emptyList()
        } else {
            val place = if (holder.isEmpty()) root else root.resolve(holder)
            entries += files(place, tracked = true).map { Entry(it.relativeTo(place).invariantSeparatorsPathString, it, null) }
            name = inside
            arguments =
                if (buf.workspaceFile || config == null) {
                    emptyList()
                } else {
                    listOf(
                        "--config",
                        host.disk.text(config)?.let(::withoutComments) ?: return skip("config", "${buf.config} is gone: run bin/entangle sync")
                    )
                }
        }
        val others = entries.filter { it.name != name }
        val fingerprint =
            listOf(
                host.disk.stamp(exe),
                sha256(workspace.orEmpty()),
                sha256(arguments.joinToString("\n")),
                buf.formats.toString(),
                unbuilt.joinToString(","),
                sha256(others.joinToString("\n") { it.name }),
                host.disk.identity(others.mapNotNull { it.file }),
            ).joinToString("#")
        return Setup(exe, others, name, arguments, buf.formats, unbuilt, fingerprint)
    }

    private fun place(worktree: Worktree, relPath: String): Path? =
        (if (isBuilt(relPath)) host.toolchain.built(worktree, relPath) else worktree.root.resolve(relPath))?.takeIf { it.isDirectory() }

    private fun isBuilt(relPath: String): Boolean =
        relPath.split('/').contains(BUILD)

    private fun files(directory: Path, tracked: Boolean): List<Path> =
        listings.get(directory to tracked) {
            if (tracked) {
                val wanted = listOf("*.$PROTO") + BUF_SETTINGS.flatMap { listOf(it, "*/$it") }
                git(directory, listOf("ls-files", "--cached", "--others", "--exclude-standard", "--") + wanted).orEmpty()
                    .lineSequence().filter(String::isNotEmpty).map(directory::resolve).filter(Files::isRegularFile).sorted().toList()
            } else {
                Files.walk(directory).use { walk -> walk.filter { it.extension == PROTO && Files.isRegularFile(it) }.sorted().toList() }
            }
        }

    private fun archive(setup: Setup, content: String): ByteArray =
        zip(setup.entries.map { it.name to (it.text?.toByteArray() ?: it.file!!.readBytes()) } + (setup.name to content.toByteArray()))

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

    private fun run(exe: Path, arguments: List<String>, input: ByteArray): Ran {
        if (!Files.isExecutable(exe)) {
            exe.toFile().setExecutable(true)
        }
        val process = ProcessBuilder(listOf(exe.toString()) + arguments).directory(host.home.scratch.toFile()).start()
        var output = ""
        var errors = ""
        val threads =
            listOf(
                Thread.ofVirtual().start {
                    try {
                        process.outputStream.use { it.write(input) }
                    } catch (_: IOException) {
                    }
                },
                Thread.ofVirtual().start {
                    output = runCatching { process.inputStream.readAllBytes().toString(Charsets.UTF_8) }.getOrDefault("")
                },
                Thread.ofVirtual().start {
                    errors = runCatching { process.errorStream.readAllBytes().toString(Charsets.UTF_8) }.getOrDefault("")
                },
            )
        if (!process.waitFor(LIMIT.toSeconds(), TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return Ran(TIMED_OUT, "", "buf did not finish in ${LIMIT.toSeconds()} s")
        }
        threads.forEach { it.join() }
        return Ran(process.exitValue(), output, errors)
    }

    private fun withoutComments(config: String): String =
        config.lineSequence().filterNot(COMMENT::matches).joinToString("\n")

    private fun said(ran: Ran): String =
        ran.errors.lineSequence().firstOrNull { it.isNotBlank() }?.take(SHOWN_LENGTH) ?: "exit ${ran.exit}"

    private fun skip(code: String, reason: String): Unable =
        Unable(Plan.Skip(code, reason))
}

private const val ARCHIVE = "-#format=zip"
private const val WORKSPACE = "buf.yaml"
private const val PROTO = "proto"
private const val BUILD = "build"
private const val COMPILE = "COMPILE"
private const val VIOLATIONS = 100
private const val TIMED_OUT = -1
private val LIMIT = Duration.ofSeconds(60)
private val COMMENT = Regex("( ?)#.*")
