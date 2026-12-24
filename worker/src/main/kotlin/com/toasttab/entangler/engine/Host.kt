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
        val sourceSet = target.relPath.removePrefix("$module/").removePrefix("src/").substringBefore('/')
        val profile = worktree.profile.models
        val test =
            when {
                profile.mainSourceSet.matches(sourceSet) -> false
                profile.testSourceSet.matches(sourceSet) -> true
                else -> otherwise(Plan.Skip("source set", "no classpath model for source set $sourceSet"))
            }
        return models.find(worktree, module, test) ?: otherwise(Plan.Skip("classpath", "no built classpath for $module in any worktree"))
    }
}

internal fun Any.call(name: String): Any? =
    javaClass.getMethod(name).invoke(this)
