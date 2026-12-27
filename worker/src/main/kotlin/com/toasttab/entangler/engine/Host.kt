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
import java.nio.file.Path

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

    fun differing(worktree: Worktree): List<String> =
        differing.get(worktree.root) { readTreeState(it)?.present.orEmpty() }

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
}
