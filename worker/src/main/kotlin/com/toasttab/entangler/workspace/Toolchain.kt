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

package com.toasttab.entangler.workspace

import com.toasttab.entangler.Fresh
import com.toasttab.entangler.analyzer.api.LintWiring
import org.tomlj.Toml
import org.tomlj.TomlTable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists

internal enum class Tool(
    val key: String,
    val groups: List<String>
) {
    DETEKT("detekt", listOf("dev.detekt")),
    COMPOSE_DETEKT("compose-detekt", listOf("io.nlopez.compose.rules")),

    ANDROID_LINT("android-lint", listOf("com.android.tools.build", "com.android.application", "com.android.library")),
}

internal fun composeDetektVersion(coordinate: String): String? =
    coordinate.removePrefix(COMPOSE_DETEKT_MODULE).takeIf { it != coordinate }

internal fun lintVersion(agp: String): String? =
    agp.substringBefore('.').toIntOrNull()?.let { "${it + AGP_TO_LINT_MAJOR}.${agp.substringAfter('.')}" }

internal val LintWiring.runs: String?
    get() = version ?: agp?.let(::lintVersion)

internal class Toolchain(
    fresh: Duration
) {
    private class Versions(
        val stamp: FileTime,
        val values: Map<String, String>
    )

    private val versions = ConcurrentHashMap<Path, Versions>()
    private val catalogs = Fresh<Path, Versions?>(fresh)
    private val artifacts = Fresh<Pair<Path, String>, Path?>(fresh)

    fun versions(catalog: Path): Map<String, String> =
        catalogs.get(catalog, ::read)?.values.orEmpty()

    private fun read(catalog: Path): Versions? {
        if (!catalog.exists()) {
            return null
        }
        val stamp = Files.getLastModifiedTime(catalog)
        return versions[catalog]?.takeIf { it.stamp == stamp } ?: Versions(stamp, catalogVersions(catalog)).also { versions[catalog] = it }
    }

    fun built(worktree: Worktree, relPath: String): Path? =
        artifacts.get(worktree.root to relPath) {
            val roots = worktree.buildRoots()
            roots.first().resolve(relPath).takeIf { it.exists() }
                ?: roots.map { it.resolve(relPath) }.filter { it.exists() }.maxByOrNull { Files.getLastModifiedTime(it) }
        }
}

internal fun catalogVersions(catalog: Path): Map<String, String> =
    catalogVersions(Toml.parse(catalog))

internal fun catalogVersions(toml: TomlTable): Map<String, String> {
    val versions = toml.getTable("versions") ?: return emptyMap()
    return versions.keySet().mapNotNull { name ->
        when (val value = versions.get(listOf(name))) {
            is String -> name to value
            is TomlTable -> RICH_VERSION_KEYS.firstNotNullOfOrNull(value::getString)?.let { name to it }
            else -> null
        }
    }.toMap()
}

internal fun catalogReferences(toml: TomlTable): Map<String, Set<String>> {
    val references = mutableMapOf<String, MutableSet<String>>()
    for ((section, owner) in listOf(
        "libraries" to { entry: TomlTable -> entry.getString("module")?.substringBefore(':') ?: entry.getString("group") },
        "plugins" to { entry: TomlTable -> entry.getString("id") }
    )) {
        val table = toml.getTable(section) ?: continue
        for (name in table.keySet()) {
            val entry = table.get(listOf(name)) as? TomlTable ?: continue
            val key = (entry.get(listOf("version")) as? TomlTable)?.getString("ref") ?: continue
            references.getOrPut(owner(entry) ?: continue) { sortedSetOf() } += key
        }
    }
    return references
}

private val RICH_VERSION_KEYS = listOf("require", "strictly", "prefer")
private const val COMPOSE_DETEKT_MODULE = "io.nlopez.compose.rules:detekt:"
private const val AGP_TO_LINT_MAJOR = 23
