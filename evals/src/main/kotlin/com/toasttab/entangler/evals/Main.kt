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

package com.toasttab.entangler.evals

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.status
import java.nio.file.Path
import kotlin.system.exitProcess

/** Runs the evals command specified by [arguments] and exits with its status. */
fun main(arguments: Array<String>) {
    val places = Places({ Installation.at(Path.of(Host.home, ".entangler")) }) { Installation.current() }
    exitProcess(evals(Host, places).status(arguments.toList()))
}

internal fun evals(machine: Machine, places: Places): CliktCommand =
    Evals().subcommands(
        InProject().subcommands(
            ProjectRun(machine, places),
            ProjectReport(machine),
            ProjectQuality(machine),
            Homes(machine),
            Steps(machine),
            Stop(machine),
            Watch(machine),
        ),
    )

private class Evals : CliktCommand(name = "evals") {
    override fun help(context: Context): String =
        "Runs tasks in a Gradle project of your own in real agent sessions, with and without entangler, and reports what entangler changed."

    override fun run() =
        Unit
}

private class InProject : CliktCommand(name = "project") {
    override fun help(context: Context): String =
        "The comparison in the project that a project file outside this repository describes."

    override fun run() =
        Unit
}
