package com.toasttab.entangler.engine

import com.toasttab.entangler.Disk
import com.toasttab.entangler.FRESH
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.Home
import com.toasttab.entangler.Settings
import com.toasttab.entangler.workspace.KOTLIN
import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.readTreeState
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries

internal class Jars(
    val files: List<Path>,
    val stamp: String,
    val missing: String?
)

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
    private val reported = Fresh<Pair<Worktree, List<String>>, Jars>(FRESH)

    fun jars(worktree: Worktree, paths: List<String>): Jars =
        reported.get(worktree to paths) {
            val files = paths.map { if (it.startsWith('/')) Path.of(it) else toolchain.built(worktree, it) ?: worktree.root.resolve(it) }
            Jars(files, disk.stamp(files), paths.zip(files).firstOrNull { (_, file) -> !disk.exists(file) }?.first)
        }

    fun differing(worktree: Worktree): List<String> =
        differing.get(worktree.root) { readTreeState(it)?.present.orEmpty() }

    fun generatedFrom(directory: Path): Long =
        written.get(directory) { module ->
            val scripts = runCatching { module.listDirectoryEntries("*.gradle*") }.getOrDefault(emptyList())
            val sources =
                runCatching {
                    Files.walk(module.resolve("src")).use { walked -> walked.filter { !it.toString().endsWith(KOTLIN) }.toList() }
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
        val sources = sourcesOf(target.relPath, module)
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

    fun steady(target: Target, classpath: ModuleClasspath, variant: String): Boolean =
        classpath.entries.all(disk::exists) &&
            models.of(target.worktree, classpath.module, sourcesOf(target.relPath, classpath.module), variant)?.stamp == classpath.stamp

    inline fun classpaths(target: Target, otherwise: (Plan.Skip) -> Nothing): List<ModuleClasspath> {
        val usual = classpath(target, otherwise)
        return models.asked(target.worktree, usual.module, sourcesOf(target.relPath, usual.module)).ifEmpty { listOf(usual) }
    }
}

internal fun sourcesOf(relPath: String, module: String): String {
    val inside = relPath.removePrefix("$module/")
    return if (inside.startsWith("src/")) inside.split('/').take(2).joinToString("/") else inside.substringBefore('/')
}
