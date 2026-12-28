package com.toasttab.entangler.analyzer.detekt

import com.toasttab.entangler.analyzer.api.KOTLIN
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries

internal fun unbuilt(own: Path, content: String, sources: List<Path>, outputs: List<Path>): List<Path> {
    val imported = IMPORT.findAll(content).map { it.groupValues[1].split('.') }.toList()
    val named =
        sources.flatMap { directory ->
            imported.flatMap { names -> (names.size downTo 2).map { directory.resolve(names.take(it).joinToString("/") + KOTLIN) } }
        }
    val beside = own.parent?.let { runCatching { it.listDirectoryEntries("*$KOTLIN") }.getOrNull() }.orEmpty().sorted()
    return (named + beside).distinct().filter { file ->
        val directory = sources.firstOrNull { file.startsWith(it) }
        file != own && directory != null && file.isRegularFile() && !built(directory.relativize(file).toString().removeSuffix(KOTLIN), outputs)
    }
}

private fun built(name: String, outputs: List<Path>): Boolean =
    outputs.any { it.resolve("$name.class").exists() || it.resolve("${name}Kt.class").exists() }

private val IMPORT = Regex("""(?m)^import\s+([\w.]+)""")
