package com.toasttab.entangler.workspace

import com.toasttab.entangler.FRESH_MILLIS
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.Home
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readLines

internal class Toolchain(private val home: Home, private val log: (String) -> Unit) {
    private class Versions(val stamp: Long, val values: Map<String, String>)

    private val versions = ConcurrentHashMap<Path, Versions>()
    private val catalogs = Fresh<Path, Versions?>(FRESH_MILLIS)
    private val directories = Fresh<Path, Boolean>(FRESH_MILLIS)
    private val artifacts = Fresh<Pair<Path, String>, Path?>(FRESH_MILLIS)
    private val fetching = ConcurrentHashMap.newKeySet<String>()

    fun version(worktree: Worktree, key: String): String? =
        catalogs.get(worktree.root.resolve(worktree.profile.versionCatalog), ::read)?.values?.get(key)

    private fun read(catalog: Path): Versions? {
        if (!catalog.exists()) {
            return null
        }
        val stamp = Files.getLastModifiedTime(catalog).toMillis()
        return versions[catalog]?.takeIf { it.stamp == stamp } ?: Versions(stamp, parse(catalog)).also { versions[catalog] = it }
    }

    fun tool(worktree: Worktree, key: String): Path? {
        val version = version(worktree, key) ?: return null
        val directory = home.tools.resolve("$key-$version")
        if (directories.get(directory) { it.isDirectory() }) {
            return directory
        }
        if (fetching.add("$key-$version")) {
            log("fetching $key $version")
            Thread.ofPlatform().daemon(true).start {
                val command = listOf(home.root.resolve("gradlew").toString(), "-q", ":tools:fetch", "-P$key.version=$version")
                val exit =
                    runCatching {
                        ProcessBuilder(command).directory(home.root.toFile()).redirectErrorStream(true).redirectOutput(home.logs.resolve("fetch.log").toFile()).start().waitFor()
                    }.getOrDefault(-1)
                log("fetch $key $version exit=$exit")
                fetching.remove("$key-$version")
            }
        }
        return null
    }

    fun built(worktree: Worktree, artifact: BuiltArtifact?): Path? {
        if (artifact == null) {
            return null
        }
        return artifacts.get(worktree.root to artifact.path) {
            val roots = worktree.buildRoots()
            roots.first().resolve(artifact.path).takeIf { it.exists() }
                ?: roots.map { it.resolve(artifact.path) }.filter { it.exists() }.maxByOrNull { Files.getLastModifiedTime(it).toMillis() }
        }
    }

    private fun parse(catalog: Path): Map<String, String> {
        val values = HashMap<String, String>()
        var inVersions = false
        for (line in catalog.readLines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("[")) {
                inVersions = trimmed == "[versions]"
            } else if (inVersions) {
                VERSION_LINE.matchEntire(trimmed)?.let { values[it.groupValues[1]] = it.groupValues[2] }
            }
        }
        return values
    }
}

private val VERSION_LINE = Regex("""([A-Za-z0-9_.-]+)\s*=\s*"([^"]+)".*""")
