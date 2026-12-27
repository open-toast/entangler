package com.toasttab.entangler.evals

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.subcommands
import com.toasttab.entangler.client.Installation
import java.nio.file.Path

/** Runs the evals command specified by [arguments]. */
fun main(arguments: Array<String>) =
    evals(Host, Places({ Installation.at(Path.of(Host.home, ".entangler")) }) { Installation.current() }).main(arguments)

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
