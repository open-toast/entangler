package com.toasttab.entangler.sync

import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.ConfigurableFileTree
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.file.SourceDirectorySet
import org.gradle.api.provider.Provider
import java.io.File
import java.nio.file.Path

internal fun ProjectReader.trees(held: Any?): List<Entry> {
    val found = mutableListOf<Entry>()

    fun add(value: Any?) {
        when (value) {
            null -> Unit

            is SourceDirectorySet -> value.srcDirs.forEach { found += tree(it, null, null) }

            is ConfigurableFileTree -> found += tree(value.dir, value.includes, value.excludes)

            is ConfigurableFileCollection -> value.from.forEach(::add)

            is Provider<*> ->
                try {
                    add(value.orNull)
                } catch (_: Exception) {
                }

            is FileCollection -> value.readOrNull<Iterable<*>>("sources")?.forEach(::add)
                ?: value.files.forEach { found += tree(it, null, null) }

            is File -> found += tree(value, null, null)

            is Path -> found += tree(value.toFile(), null, null)

            is FileSystemLocation -> found += tree(value.asFile, null, null)

            is Iterable<*> -> value.forEach(::add)

            is CharSequence -> found += tree(project.file(value.toString()), null, null)
        }
    }

    add(held)
    return found.distinct()
}

private fun ProjectReader.tree(at: File, includes: Collection<String>?, excludes: Collection<String>?): Entry {
    val tree = entry("path" to rel(at))
    if (!includes.isNullOrEmpty()) {
        tree["includes"] = includes.toList()
    }
    if (!excludes.isNullOrEmpty()) {
        tree["excludes"] = excludes.toList()
    }
    return tree
}
