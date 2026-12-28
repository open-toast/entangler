package com.toasttab.entangler.analyzer.api

import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries

const val KOTLIN = ".kt"

/** The path to a project's main source set relative to the project directory. */
const val MAIN_SOURCES = "src/main"

/** The module-relative path to the main manifest used when the lint model doesn't specify one. */
const val MAIN_MANIFEST = "$MAIN_SOURCES/AndroidManifest.xml"

/** Returns true if [relPath] points to an XML resource in any configuration of a source set, such as a values, layout or drawable file. */
fun isResource(relPath: String): Boolean =
    RESOURCE_FILE.containsMatchIn(relPath)

/**
 * Returns the other configurations of [relPath] under [root] that lint compares with it, such as translated values files or
 * landscape layouts. Searches sibling directories of the same resource type for files with the same name and returns the
 * sorted relative paths that [exists] confirms are present.
 */
fun configurations(root: Path, relPath: String, exists: (Path) -> Boolean): List<String> {
    val directory = relPath.substringBeforeLast('/')
    val resources = directory.substringBeforeLast('/')
    val type = directory.substringAfterLast('/').substringBefore('-')
    val name = relPath.substringAfterLast('/')
    return runCatching { root.resolve(resources).listDirectoryEntries("{$type,$type-*}") }.getOrDefault(emptyList())
        .map { "$resources/${it.fileName}/$name" }
        .filter { it != relPath && exists(root.resolve(it)) }
        .sorted()
}

/** Returns the source set directory containing [relPath], relative to the module directory [module], such as `src/main`. */
fun sourcesOf(relPath: String, module: String): String {
    val inside = relPath.removePrefix("$module/")
    return if (inside.startsWith("src/")) inside.split('/').take(2).joinToString("/") else inside.substringBefore('/')
}

private val RESOURCE_FILE = Regex("""(^|/)src/[^/]+/res/[^/]+/[^/]+\.xml$""")
