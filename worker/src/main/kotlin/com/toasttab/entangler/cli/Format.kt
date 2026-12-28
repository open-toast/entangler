package com.toasttab.entangler.cli

import com.toasttab.entangler.analyzer.api.Formatting
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktrees
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class Format(
    private val worktrees: Worktrees,
    private val wirings: Wirings,
    private val formatters: List<(Target) -> Formatting>,
) {
    fun rewrite(file: Path): String {
        val (worktree, relPath) = worktrees.find(file) ?: return outside(file)
        val content = runCatching { file.readText() }.getOrElse { return "$file: unreadable\n" }
        wirings.need(worktree, relPath)
        val target = Target(worktree, relPath, content)
        val done =
            when (
                val result =
                    runCatching { formatters.firstNotNullOfOrNull { format -> format(target).takeIf { it != Formatting.NotCovered } } }
                        .getOrElse { return "$relPath: ${it.toString().take(240)}\n" }
            ) {
                null, Formatting.NotCovered -> return "$relPath: no formatter of the build covers this file\n"
                is Formatting.Unable -> return "$relPath: ${result.reason}\n"
                is Formatting.Done -> result
            }
        val changed = done.content != content
        if (changed) {
            if (runCatching { file.readText() }.getOrNull() != content) {
                return "$relPath: changed while it was being formatted, so it was left as it is. Run the command again.\n"
            }
            file.writeText(done.content)
        }
        if (done.uncorrected.isNotEmpty()) {
            val did = if (changed) "formatted, but" else "left as it is, because"
            return "$relPath: $did formatting cannot correct:\n" + done.uncorrectedLines().joinToString("") { "  $it\n" }
        }
        return if (changed) "$relPath: formatted\n" else "$relPath: already formatted\n"
    }
}
