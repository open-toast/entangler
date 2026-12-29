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

package com.toasttab.entangler.regression

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import java.time.Clock

/** Runs the regression command specified by [arguments] and exits with 0 if all checks pass. */
fun main(arguments: Array<String>) =
    regression().main(arguments)

/**
 * Runs the regression command specified by [arguments], prints the same output as the CLI, and returns its exit status. A
 * status of 0 means all checks passed.
 */
fun status(arguments: List<String>): Int =
    try {
        regression().parse(arguments)
        0
    } catch (result: ProgramResult) {
        result.statusCode
    } catch (error: CliktError) {
        error.message?.let(System.err::println)
        error.statusCode
    }

internal fun regression(): CliktCommand =
    Clock.systemUTC().let { clock -> Regression().subcommands(AgainstGradle(), ShellSession(clock), AgentSession(clock), Extension()) }

private class Regression : CliktCommand(name = "regression") {
    override fun help(context: Context): String =
        "Runs entangler against the to-do app, a small Android app, and says line by line what held."

    override fun run() =
        Unit
}
