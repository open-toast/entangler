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
    fun classpath(target: Target): Result<ModuleClasspath> {
        val worktree = target.worktree
        val module = worktree.moduleOf(target.relPath) ?: return Result.failure(IllegalStateException("not inside a Gradle module"))
        val sourceSet = target.relPath.removePrefix("$module/").removePrefix("src/").substringBefore('/')
        val models = worktree.profile.models
        val test =
            when {
                models.mainSourceSet.matches(sourceSet) -> false
                models.testSourceSet.matches(sourceSet) -> true
                else -> return Result.failure(IllegalStateException("no classpath model for source set $sourceSet"))
            }
        val classpath = this.models.find(worktree, module, test) ?: return Result.failure(IllegalStateException("no built classpath for $module in any worktree"))
        return Result.success(classpath)
    }
}

internal fun Any.call(name: String): Any? =
    javaClass.getMethod(name).invoke(this)
