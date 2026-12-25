package com.toasttab.entangler.sync

import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.ConfigurableFileTree
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.file.SourceDirectorySet
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.util.PatternSet
import java.io.File
import java.nio.file.Path

internal fun ProjectReader.trees(held: Any?): List<Entry> {
    val found = mutableListOf<Entry>()

    fun add(value: Any?) {
        when (value) {
            null -> Unit

            is SourceDirectorySet -> {
                val includes = listOf(value.includes, value.filter.includes).filter { it.isNotEmpty() }
                val exact = includes.size < 2 && !tests(value.filter) && !tests(value.field("patterns"))
                value.srcDirs.forEach { found += tree(it, includes.firstOrNull(), value.excludes + value.filter.excludes, exact) }
            }

            is ConfigurableFileTree -> found += tree(value.dir, value.includes, value.excludes, !tests(value.patterns))

            is ConfigurableFileCollection -> value.from.forEach(::add)

            is Provider<*> ->
                try {
                    add(value.orNull)
                } catch (_: Exception) {
                }

            is FileCollection -> value.readOrNull<Iterable<*>>("sources")?.forEach(::add)
                ?: value.files.forEach { found += tree(it) }

            is File -> found += tree(value)

            is Path -> found += tree(value.toFile())

            is FileSystemLocation -> found += tree(value.asFile)

            is Iterable<*> -> value.forEach(::add)

            is CharSequence -> found += tree(project.file(value.toString()))
        }
    }

    add(held)
    return found.distinct()
}

private fun tests(patterns: Any?): Boolean =
    (patterns as? PatternSet)?.let { it.includeSpecs.isNotEmpty() || it.excludeSpecs.isNotEmpty() } == true

private fun ProjectReader.tree(
    at: File,
    includes: Collection<String>? = null,
    excludes: Collection<String>? = null,
    exact: Boolean = true
): Entry {
    val tree = entry("path" to rel(at))
    if (!includes.isNullOrEmpty()) {
        tree["includes"] = includes.toList()
    }
    if (!excludes.isNullOrEmpty()) {
        tree["excludes"] = excludes.toList()
    }
    if (!exact) {
        tree["inexact"] = true
    }
    return tree
}
