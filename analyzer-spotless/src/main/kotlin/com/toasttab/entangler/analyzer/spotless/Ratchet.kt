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

package com.toasttab.entangler.analyzer.spotless

import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.answered
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries

internal class Ratchet(
    private val host: Host
) {
    private val bases = host.fresh<Pair<Path, String>, String>()
    private val held = host.spanned<Triple<Path, String, String>, Map<String, String>>(RATCHET_ASKED)
    private val tracked = host.spanned<Pair<Path, String>, Set<String>>(RATCHET_ASKED)
    private val ignored = host.spanned<Pair<Path, String>, Ignored>(RATCHET_ASKED)
    private val ignoredAlone = host.spanned<Pair<Path, String>, Boolean>(RATCHET_ASKED)
    private val namings = host.spanned<Path, Naming>(RATCHET_ASKED)
    private val stored = host.spanned<Triple<Path, String, String>, Set<String>>(RATCHET_ASKED)

    private class Ignored(
        val asked: Set<String>,
        val ignored: Set<String>
    )

    fun base(root: Path, ref: String): String? =
        bases
            .get(root to ref) { _ ->
                val named = git(root, "rev-parse", "--verify", "--quiet", "$ref^{commit}")
                named?.let { commit -> git(root, "merge-base", commit, "HEAD") ?: commit }.orEmpty()
            }
            .ifEmpty { null }

    fun differs(root: Path, base: String, target: Target): Boolean {
        val path = target.relPath
        val directory = path.substringBeforeLast('/', "")
        val commit = held.get(Triple(root, base, directory)) { holds(root, base, directory) }[path]
        if (commit == null) {
            val known = tracked.get(root to directory) { tracks(root, directory) }
            return path in known || !ignores(root, directory, path, known)
        }
        val content = target.content.toByteArray()
        val digest = namings.get(root) { naming(root) }.digest
        val asWritten = digest != null && path in stored.get(Triple(root, base, directory)) { storedAsWritten(root, directory, base) }
        val here = if (digest != null && asWritten) blob(digest, content).takeIf { it.length == commit.length } else null
        return (here ?: host.processes.answered(root, listOf("hash-object", "--stdin", "--path", path), content)?.trim()) != commit
    }

    private fun naming(root: Path): Naming {
        val set =
            listed(root, listOf("config", "-z", "--get-regexp", CONVERTING), NO).associate { entry ->
                entry.substringBefore(LINE) to entry.substringAfter(LINE, SET)
            }
        val unchanged = set[LINE_ENDS]?.lowercase().let { it == null || it in OFF }
        return Naming(DIGESTS[set[OBJECT_FORMAT] ?: SHA1].takeIf { unchanged })
    }

    private fun storedAsWritten(root: Path, directory: String, base: String): Set<String> {
        val paths = held.get(Triple(root, base, directory)) { holds(root, base, directory) }.keys
        val input = paths.joinToString("") { "$it$NUL" }.toByteArray()
        val said = host.processes.answered(root, listOf("check-attr", "-z", "--stdin") + CONVERTING_ATTRIBUTES, input).orEmpty()
        val unspecified = said.split(NUL).chunked(ATTRIBUTE_FIELDS).filter { it.size == ATTRIBUTE_FIELDS && it.last() == UNSPECIFIED }
        val silent = unspecified.groupingBy { it.first() }.eachCount()
        return paths.filterTo(mutableSetOf()) { silent[it] == CONVERTING_ATTRIBUTES.size }
    }

    private fun holds(root: Path, base: String, directory: String): Map<String, String> {
        val within = if (directory.isEmpty()) emptyList() else listOf("--", "$LITERAL$directory/")
        return listed(root, listOf("ls-tree", "-z", base) + within).associate { entry ->
            entry.substringAfter(TAB) to entry.substringBefore(TAB).substringAfterLast(' ')
        }
    }

    private fun tracks(root: Path, directory: String): Set<String> {
        val within = if (directory.isEmpty()) "" else "${directory.replace(GLOB_CHARACTER) { "\\${it.value}" }}/"
        return listed(root, listOf("ls-files", "-z", "--", "$GLOB$within*")).toSet()
    }

    private fun ignores(root: Path, directory: String, path: String, tracked: Set<String>): Boolean {
        val together =
            ignored.get(root to directory) {
                val asked = untracked(root, directory, tracked) + path
                Ignored(asked, ignored(root, asked))
            }
        return if (path in together.asked) path in together.ignored else ignoredAlone.get(root to path) { path in ignored(root, setOf(path)) }
    }

    private fun untracked(root: Path, directory: String, tracked: Set<String>): Set<String> =
        runCatching { root.resolve(directory).listDirectoryEntries() }
            .getOrDefault(emptyList())
            .filter { it.isRegularFile(LinkOption.NOFOLLOW_LINKS) }
            .map { root.relativize(it).toString() }
            .filterTo(mutableSetOf()) { it !in tracked && !it.startsWith(MAGIC) }

    private fun ignored(root: Path, paths: Set<String>): Set<String> {
        val input = paths.joinToString("") { "$it$NUL" }.toByteArray()
        val said = host.processes.answered(root, listOf("check-ignore", "-z", "--stdin"), input, NO).orEmpty()
        return said.split(NUL).filterTo(mutableSetOf(), String::isNotEmpty)
    }

    private fun listed(root: Path, arguments: List<String>, no: Int? = null): List<String> =
        host.processes.answered(root, arguments, no = no).orEmpty().split(NUL).filter(String::isNotEmpty)

    private fun git(root: Path, vararg arguments: String): String? =
        host.processes.answered(root, arguments.toList(), no = NO)?.trim()?.ifEmpty { null }
}

private class Naming(
    val digest: String?
)

internal fun blob(digest: String, content: ByteArray): String {
    val hashing = MessageDigest.getInstance(digest)
    hashing.update("blob ${content.size}$NUL".toByteArray())
    return HexFormat.of().formatHex(hashing.digest(content))
}

/** The counter for Git queries the ratchet makes about a directory's files during a span of work. */
const val RATCHET_ASKED = "ratchet asked"

private const val NO = 1
private const val NUL = '\u0000'
private const val TAB = '\t'
private const val LINE = '\n'

private const val CONVERTING = """^(core\.autocrlf|extensions\.objectformat)$"""
private const val LINE_ENDS = "core.autocrlf"
private const val OBJECT_FORMAT = "extensions.objectformat"

private const val SET = "true"
private val OFF = setOf("false", "no", "off", "0")
private const val SHA1 = "sha1"
private val DIGESTS = mapOf(SHA1 to "SHA-1", "sha256" to "SHA-256")

private val CONVERTING_ATTRIBUTES = listOf("text", "eol", "crlf", "ident", "filter", "working-tree-encoding")

private const val ATTRIBUTE_FIELDS = 3
private const val UNSPECIFIED = "unspecified"

private const val LITERAL = ":(literal)"

private const val GLOB = ":(glob)"

private const val MAGIC = ":"
private val GLOB_CHARACTER = Regex("""[\\*?\[]""")
