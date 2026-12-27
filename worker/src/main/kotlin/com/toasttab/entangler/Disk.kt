package com.toasttab.entangler

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

internal class Disk(
    fresh: Duration,
    unused: Duration
) {
    private class Read<V>(
        val stamp: String,
        val value: V
    )

    private val stamps = Fresh<Path, String>(fresh)
    private val listings = Caffeine.newBuilder().expireAfterAccess(unused).build<Path, Read<List<Path>>>()
    private val hashes = Caffeine.newBuilder().expireAfterAccess(unused).build<Path, Read<String>>()
    private val texts = Caffeine.newBuilder().expireAfterAccess(unused).build<Path, Read<String>>()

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
        remembered(listings, directory, stamp(directory)) {
            if (directory.isDirectory()) directory.listDirectoryEntries("*.jar").sorted() else emptyList()
        }

    private fun <V : Any> remembered(known: Cache<Path, Read<V>>, file: Path, stamp: String, read: () -> V): V {
        known.getIfPresent(file)?.takeIf { it.stamp == stamp }?.let { return it.value }
        return read().also { known.put(file, Read(stamp, it)) }
    }

    private fun stampOf(file: Path): String =
        try {
            file.fileSystem.provider().readAttributesIfExists(file, BasicFileAttributes::class.java)
                ?.let { "$file:${it.lastModifiedTime().to(TimeUnit.NANOSECONDS)}:${it.size()}" }
                ?: MISSING
        } catch (_: IOException) {
            MISSING
        }
}

private const val MISSING = "-"

internal fun sha256(text: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

internal fun sha256(file: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    DigestInputStream(Files.newInputStream(file), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
    return HexFormat.of().formatHex(digest.digest())
}
