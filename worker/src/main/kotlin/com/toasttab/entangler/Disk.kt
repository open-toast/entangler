package com.toasttab.entangler

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

internal class Disk {
    private class Read(
        val stamp: String,
        val value: String
    )

    private val stamps = Fresh<Path, String>(FRESH_MILLIS)
    private val listings = Fresh<Path, List<Path>>(FRESH_MILLIS)
    private val hashes = ConcurrentHashMap<Path, Read>()
    private val texts = ConcurrentHashMap<Path, Read>()

    fun stamp(files: List<Path?>): String =
        files.joinToString("|") { if (it == null) MISSING else stamps.get(it, ::stampOf) }

    fun stamp(file: Path?): String =
        if (file == null) MISSING else stamps.get(file, ::stampOf)

    fun exists(file: Path): Boolean =
        stamp(file) != MISSING

    fun identity(files: List<Path?>): String =
        files.joinToString("|") { file ->
            val stamp = stamp(file)
            if (file == null || stamp == MISSING) MISSING else remembered(hashes, file, stamp) { sha256(file) }
        }

    fun text(file: Path): String? {
        val stamp = stamp(file)
        return if (stamp == MISSING) null else remembered(texts, file, stamp) { Files.readString(file) }
    }

    /** Returns a sorted list of jars directly inside [directory]. */
    fun jars(directory: Path): List<Path> =
        listings.get(directory) { if (it.isDirectory()) it.listDirectoryEntries("*.jar").sorted() else emptyList() }

    private fun remembered(known: ConcurrentHashMap<Path, Read>, file: Path, stamp: String, read: () -> String): String {
        known[file]?.takeIf { it.stamp == stamp }?.let { return it.value }
        return read().also { known[file] = Read(stamp, it) }
    }

    private fun stampOf(file: Path): String {
        val probe = file.toFile()
        return if (probe.exists()) "${probe.path}:${probe.lastModified()}:${probe.length()}" else MISSING
    }
}

private const val MISSING = "-"

internal fun sha256(text: String): String =
    sha256(text.toByteArray())

internal fun sha256(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

private fun sha256(file: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(1 shl 16)
    Files.newInputStream(file).use { input ->
        var read = input.read(buffer)
        while (read >= 0) {
            digest.update(buffer, 0, read)
            read = input.read(buffer)
        }
    }
    return HexFormat.of().formatHex(digest.digest())
}
