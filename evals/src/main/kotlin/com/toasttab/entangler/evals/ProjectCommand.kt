package com.toasttab.entangler.evals

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.path

internal abstract class ProjectCommand(
    protected val machine: Machine,
    name: String,
) : CliktCommand(name = name) {
    private val file by option("--project", help = "The project file").path().required()

    protected fun project(): ProjectFile =
        ProjectFile(file, machine.home)
}
