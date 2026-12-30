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
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.status
import java.time.Clock
import kotlin.system.exitProcess

/** Runs the regression command specified by [arguments] and exits with 0 if all checks pass. */
fun main(arguments: Array<String>) {
    exitProcess(status(arguments.toList()))
}

/**
 * Runs the regression command specified by [arguments], prints the same output as the CLI, and returns its exit status. A
 * status of 0 means all checks passed.
 */
fun status(arguments: List<String>): Int =
    regression { Site(Installation.current(), System.getenv(), System.getProperty("user.home")) }.status(arguments)

internal fun regression(site: () -> Site): CliktCommand =
    Clock.systemUTC().let { clock ->
        Regression().subcommands(AgainstGradle(site), ShellSession(site, clock) { Thread.sleep(it) }, AgentSession(site, clock), Extension(site))
    }

private class Regression : CliktCommand(name = "regression") {
    override fun help(context: Context): String =
        "Runs entangler against the to-do app, a small Android app, and says line by line what held."

    override fun run() =
        Unit
}
