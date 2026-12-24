package com.toasttab.entangler.workspace

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

internal class TreeState(val fingerprint: String, val present: List<String>)

/**
 * Keep the two Git calls separate. Asking for all untracked files in the status call makes Git walk the whole tree instead
 * of using its untracked cache.
 */
internal fun readTreeState(root: Path): TreeState? {
    val status = git(root, listOf("status", "--porcelain=v2", "--branch", "--untracked-files=normal", "-z")) ?: return null
    val records = status.split(NUL)
    val digest = MessageDigest.getInstance("SHA-256")
    val present = mutableListOf<String>()
    val directories = mutableListOf<String>()
    var index = 0
    while (index < records.size) {
        val record = records[index++]
        val fieldsBeforePath = record.firstOrNull()?.let(FIELDS_BEFORE_PATH::get)
        if (fieldsBeforePath == null) {
            if (record.startsWith(COMMIT_HEADER)) {
                digest.add(record)
            }
            continue
        }
        val path = record.split(' ', limit = fieldsBeforePath + 1).getOrNull(fieldsBeforePath) ?: continue
        digest.add(record)
        if (record[0] == RENAMED) {
            digest.add(records.getOrElse(index++) { "" })
        }
        if (path.endsWith('/')) {
            directories += path
            continue
        }
        digest.add(identity(root.resolve(path)))
        if (record[0] == UNTRACKED || 'D' !in record.substring(2, 4)) {
            present += path
        }
    }
    if (directories.isNotEmpty()) {
        val inside = git(root, listOf("ls-files", "--others", "--exclude-standard", "-z", "--") + directories) ?: return null
        inside.split(NUL).filter(String::isNotEmpty).take(UNTRACKED_LIMIT).forEach { path ->
            digest.add(path)
            digest.add(identity(root.resolve(path)))
            present += path
        }
    }
    return TreeState(HexFormat.of().formatHex(digest.digest()), present)
}

internal fun readCommitted(root: Path, paths: List<String>): Map<String, String> {
    if (paths.isEmpty()) {
        return emptyMap()
    }
    return runCatching {
        val process = ProcessBuilder("git", "-C", root.toString(), "--no-optional-locks", "cat-file", "--batch").redirectError(ProcessBuilder.Redirect.DISCARD).start()
        Thread.ofVirtual().start {
            try {
                process.outputStream.use { requests -> paths.forEach { requests.write("HEAD:$it\n".toByteArray()) } }
            } catch (_: IOException) {
            }
        }
        val output = process.inputStream.readAllBytes()
        process.waitFor()
        committed(output, paths)
    }.getOrDefault(emptyMap())
}

private fun committed(output: ByteArray, paths: List<String>): Map<String, String> {
    val contents = mutableMapOf<String, String>()
    var position = 0
    for (path in paths) {
        val lineEnd = (position until output.size).firstOrNull { output[it] == LINE_FEED } ?: break
        val header = String(output, position, lineEnd - position, Charsets.UTF_8)
        position = lineEnd + 1
        if (header.endsWith(" missing")) {
            continue
        }
        val (_, type, bytes) = header.split(' ')
        if (type == "blob") {
            contents[path] = String(output, position, bytes.toInt(), Charsets.UTF_8)
        }
        position += bytes.toInt() + 1
    }
    return contents
}

private fun git(root: Path, arguments: List<String>): String? =
    runCatching {
        val process = ProcessBuilder(listOf("git", "-C", root.toString(), "--no-optional-locks") + arguments).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
        output.takeIf { process.waitFor() == 0 }
    }.getOrNull()

private fun identity(file: Path): String =
    try {
        val attributes = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        "${attributes.size()}:${attributes.lastModifiedTime().to(TimeUnit.NANOSECONDS)}"
    } catch (_: IOException) {
        "absent"
    }

private fun MessageDigest.add(text: String) {
    update(text.toByteArray())
    update(0)
}

private const val NUL = '\u0000'
private const val LINE_FEED: Byte = 10
private const val UNTRACKED_LIMIT = 5_000
private const val RENAMED = '2'
private const val UNTRACKED = '?'
private const val COMMIT_HEADER = "# branch.oid "

private val FIELDS_BEFORE_PATH = mapOf('1' to 8, RENAMED to 9, 'u' to 10, UNTRACKED to 1)
