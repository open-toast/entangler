package com.toasttab.entangler

import com.toasttab.entangler.engine.Baselines
import com.toasttab.entangler.engine.Host
import com.toasttab.entangler.engine.Shadows
import com.toasttab.entangler.engine.Target
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.name

internal class SyncedEngine(
    rootProject: String,
    app: String
) {
    val synced = SyncedRepository()
    val host: Host

    init {
        val home = synced.home
        synced.report(synced.main, rootProject, app)
        Files.createSymbolicLink(home.tools, Path.of(System.getProperty("entangler.tools")))
        home.bridges.createDirectories()
        System.getProperty("entangler.bridges").split(File.pathSeparator).map(Path::of).forEach {
            Files.createSymbolicLink(home.bridges.resolve(it.name), it)
        }
        val disk = Disk()
        val toolchain = Toolchain(home) {}
        val wirings = Wirings(home, disk, toolchain, Runnable::run) {}
        wirings.sync(synced.worktree)
        host =
            Host(
                home,
                Settings(home, emptyMap()),
                toolchain,
                wirings,
                ModuleModels(0, Runnable::run, wirings::of),
                Baselines(home.scratch, disk),
                Shadows(home.scratch, disk),
                disk
            ) {
            }
    }

    fun target(relPath: String, content: String): Target =
        Target(synced.worktree, relPath, content)
}
