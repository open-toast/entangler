/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler

import com.toasttab.entangler.workspace.syncArguments
import org.gradle.testkit.runner.GradleRunner
import java.io.File
import java.nio.file.Path

internal fun gradleOf(root: Path, vararg tasks: String): GradleRunner =
    GradleRunner
        .create()
        .withProjectDir(root.toFile())
        .withPluginClasspath(System.getProperty("entangler.syncPlugins").split(File.pathSeparator).map(::File))
        .withArguments(tasks.toList() + listOf("--offline", "--console=plain"))

internal fun syncOf(root: Path, reported: Path, vararg more: String): GradleRunner =
    GradleRunner
        .create()
        .withProjectDir(root.toFile())
        .withPluginClasspath(System.getProperty("entangler.syncPlugins").split(File.pathSeparator).map(::File))
        .withArguments(
            syncArguments(
                Path.of(System.getProperty("entangler.syncScript")),
                System.getProperty("entangler.syncLogic").split(File.pathSeparator).map(Path::of),
                reported,
                root
            ) +
                "-q" + more
        )
