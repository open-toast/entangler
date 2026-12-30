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

package com.toasttab.entangler.bench

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.status
import kotlin.system.exitProcess

/** Runs the benchmark command specified by [arguments] and exits with its status. */
fun main(arguments: Array<String>) {
    exitProcess(bench(clientOf(Installation.current())) { generateSequence(::readlnOrNull) }.status(arguments.toList()))
}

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
