package com.toasttab.entangler

import org.gradle.testkit.runner.GradleRunner
import java.io.File
import java.nio.file.Path

internal fun syncOf(root: Path, reported: Path, vararg more: String): GradleRunner =
    GradleRunner.create()
        .withProjectDir(root.toFile())
        .withPluginClasspath(System.getProperty("entangler.syncPlugins").split(File.pathSeparator).map(::File))
        .withArguments(
            listOf(
                "-I",
                System.getProperty("entangler.syncScript"),
                "entanglerModel",
                "-Dentangler.classpath=${System.getProperty("entangler.syncLogic")}",
                "-Dentangler.out=$reported",
                "-Dentangler.root=$root",
                "-q"
            ) + more
        )
