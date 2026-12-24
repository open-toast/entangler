package com.toasttab.entangler.engine

import com.toasttab.entangler.Disk
import com.toasttab.entangler.Home
import com.toasttab.entangler.Settings
import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.Toolchain

internal class Host(
    val home: Home,
    val settings: Settings,
    val toolchain: Toolchain,
    val models: ModuleModels,
    val baselines: Baselines,
    val shadows: Shadows,
    val disk: Disk,
    val report: (String) -> Unit,
) {
    /**
     * Returns the compile classpath for the target's source set in its module. Calls [otherwise] with the reason if the classpath is
     * unavailable.
     */
    inline fun classpath(target: Target, otherwise: (Plan.Skip) -> Nothing): ModuleClasspath {
        val worktree = target.worktree
        val module = worktree.moduleOf(target.relPath) ?: otherwise(Plan.Skip("module", "not inside a Gradle module"))
        val inside = target.relPath.removePrefix("$module/")
        val sources = if (inside.startsWith("src/")) inside.split('/').take(2).joinToString("/") else inside.substringBefore('/')
        return models.find(worktree, module, sources) ?: otherwise(Plan.Skip("classpath", "no worktree has built a lint model that covers $module/$sources"))
    }
}

internal fun Any.call(name: String): Any? =
    javaClass.getMethod(name).invoke(this)
