package com.toasttab.entangler.analyzer.detekt

import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.tool.CompileError
import java.nio.file.Path

internal fun names(content: String, entries: List<Path>, packages: (Path) -> Set<String>): Boolean {
    val own = PACKAGE.find(content)?.groupValues?.get(1)
    return entries.any { entry -> packages(entry).any { it == own || "$it." in content } }
}

internal fun elsewhere(errors: List<CompileError>, variant: String): List<Finding> =
    compilerFindings(errors, false).map { it.copy(message = "does not compile for ${variant.replaceFirstChar(Char::lowercase)}: ${it.message}") }

private val PACKAGE = Regex("""(?m)^package\s+([\w.]+)""")
