package com.toasttab.entangler.regression

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.subcommands

/** Runs the regression command specified by [arguments] and exits with 0 if all checks pass. */
fun main(arguments: Array<String>) =
    Regression().subcommands(AgainstGradle(), ShellSession(), AgentSession()).main(arguments)

private class Regression : CliktCommand(name = "regression") {
    override fun help(context: Context): String =
        "Runs entangler against the to-do app, a small Android app, and says line by line what held."

    override fun run() =
        Unit
}
