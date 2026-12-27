package com.toasttab.entangler.engine

import com.toasttab.entangler.Disk
import com.toasttab.entangler.FRESH
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.Home
import com.toasttab.entangler.Settings
import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.readTreeState
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries

internal class Host(
    val home: Home,
    val settings: Settings,
    val toolchain: Toolchain,
    val wirings: Wirings,
    val models: ModuleModels,
    val baselines: Baselines,
    val shadows: Shadows,
    val disk: Disk,
) {
    private val differing = Fresh<Path, List<String>>(FRESH)
    private val written = Fresh<Path, Long>(FRESH)

    fun differing(worktree: Worktree): List<String> =
        differing.get(worktree.root) { readTreeState(it)?.present.orEmpty() }

    fun generatedFrom(directory: Path): Long =
        written.get(directory) { module ->
            val scripts = runCatching { module.listDirectoryEntries("*.gradle*") }.getOrDefault(emptyList())
            val sources =
                runCatching {
                    Files.walk(module.resolve("src")).use { walked -> walked.filter { !it.toString().endsWith(".kt") }.toList() }
                }.getOrDefault(emptyList())
            (scripts + sources).maxOfOrNull { it.toFile().lastModified() } ?: 0
        }

    /**
     * Returns the compile classpath for the target's source set in its module. Calls [otherwise] with the reason if the classpath is
     * unavailable.
     */
    inline fun classpath(target: Target, otherwise: (Plan.Skip) -> Nothing): ModuleClasspath {
        val worktree = target.worktree
        val owner = wirings.of(worktree).owner(target.relPath)
        val module = owner?.dir?.takeIf { it.isNotEmpty() } ?: otherwise(Plan.Skip("module", "not inside a synced Gradle module"))
        val inside = target.relPath.removePrefix("$module/")
        val sources = if (inside.startsWith("src/")) inside.split('/').take(2).joinToString("/") else inside.substringBefore('/')
        val missing =
            if (owner.lint == null) {
                "$module does not run Android lint, whose model is where a classpath comes from"
            } else {
                "no worktree has built a lint model that covers $module/$sources"
            }
        return models.find(worktree, module, sources) ?: otherwise(Plan.Skip("classpath", missing))
    }

    fun steady(target: Target, classpath: ModuleClasspath): Boolean =
        classpath.entries.all(disk::exists) && classpath(target) { return false }.stamp == classpath.stamp

    inline fun classpaths(target: Target, otherwise: (Plan.Skip) -> Nothing): List<ModuleClasspath> {
        val usual = classpath(target, otherwise)
        val inside = target.relPath.removePrefix("${usual.module}/")
        val sources = if (inside.startsWith("src/")) inside.split('/').take(2).joinToString("/") else inside.substringBefore('/')
        return models.asked(target.worktree, usual.module, sources).ifEmpty { listOf(usual) }
    }
}
