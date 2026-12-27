package com.toasttab.entangler.bench

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.subcommands
import com.toasttab.entangler.client.Installation

/** Runs the benchmark command specified by [arguments]. */
fun main(arguments: Array<String>) =
    bench(clientOf(Installation.current())) { generateSequence(::readlnOrNull) }.main(arguments)

internal fun bench(client: Client, input: () -> Sequence<String>): CliktCommand =
    Bench().subcommands(
        Analyzers(client),
        Burst(client),
        Consistency(client),
        Coverage(client),
        Cycle(client),
        Git(client),
        Hooks(client),
        Idle(client),
        JfrOwners(input),
        JfrTree(input),
        Load(client),
        Locks(input),
        Rules(client, ALONE_SECONDS),
        Threads(client),
    )

private class Bench : CliktCommand(name = "bench") {
    override fun help(context: Context): String =
        "Measures a running worker: what checks and hooks cost, where the time goes, and whether analyses agree under load."

    override fun run() =
        Unit
}

private const val ALONE_SECONDS = 1.0
