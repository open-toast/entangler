package com.toasttab.entangler.evals

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.subcommands
import com.toasttab.entangler.client.Installation

/** Runs the evals command specified by [arguments]. */
fun main(arguments: Array<String>) =
    evals(Host, Places(Host.home) { Installation.current() }).main(arguments)

internal fun evals(machine: Machine, places: Places): CliktCommand =
    Evals().subcommands(
        Run(machine, places),
        Report(places),
        Quality(machine, places),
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
        "Runs coding tasks in real agent sessions, with and without entangler, and reports what entangler changed."

    override fun run() =
        Unit
}

private class InProject : CliktCommand(name = "project") {
    override fun help(context: Context): String =
        "The same comparison in a large Gradle project of your own, which a project file outside this repository describes."

    override fun run() =
        Unit
}
