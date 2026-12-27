package com.toasttab.entangler.engine

import com.toasttab.entangler.bridge.protocol.CompileError
import java.nio.file.Path
import java.time.Duration

internal fun names(content: String, entries: List<Path>, packages: (Path) -> Set<String>): Boolean {
    val own = PACKAGE.find(content)?.groupValues?.get(1)
    return entries.any { entry -> packages(entry).any { it == own || "$it." in content } }
}

internal fun elsewhere(errors: List<CompileError>, variant: String): List<Finding> =
    compilerFindings(errors, false).map { it.copy(message = "does not compile for ${variant.replaceFirstChar(Char::lowercase)}: ${it.message}") }

internal fun current(written: Long, usual: Long, script: Long): Boolean =
    written >= script && written >= usual - SAME_BUILD.toMillis()

private val PACKAGE = Regex("""(?m)^package\s+([\w.]+)""")

private val SAME_BUILD = Duration.ofMinutes(20)
