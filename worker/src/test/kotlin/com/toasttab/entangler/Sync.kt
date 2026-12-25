package com.toasttab.entangler

import com.toasttab.entangler.workspace.syncArguments
import org.gradle.testkit.runner.GradleRunner
import java.io.File
import java.nio.file.Path

internal fun syncOf(root: Path, reported: Path, vararg more: String): GradleRunner =
    GradleRunner.create()
        .withProjectDir(root.toFile())
        .withPluginClasspath(System.getProperty("entangler.syncPlugins").split(File.pathSeparator).map(::File))
        .withArguments(
            syncArguments(
                Path.of(System.getProperty("entangler.syncScript")),
                Path.of(System.getProperty("entangler.syncLogic")),
                reported,
                root
            ) +
                "-q" + more
        )
