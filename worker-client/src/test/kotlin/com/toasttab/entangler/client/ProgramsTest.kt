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

package com.toasttab.entangler.client

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private class Program : CliktCommand(name = "program") {
    override fun run() =
        Unit
}

private class Ending(
    private val status: Int?
) : CliktCommand(name = "ending") {
    override fun run() {
        status?.let { throw ProgramResult(it) }
    }
}

private class Refusing : CliktCommand(name = "refusing") {
    override fun run(): Unit =
        throw refusal("not here")
}

private fun program(status: Int?): CliktCommand =
    Program().subcommands(Ending(status), Refusing())

class ProgramsTest {
    @Test
    fun `commands return 0 on completion or their explicit exit status`() {
        assertThat(program(null).status(listOf("ending"))).isEqualTo(0)
        assertThat(program(3).status(listOf("ending"))).isEqualTo(3)
    }

    @Test
    fun `help exits with 0, refusal with 1 and unknown commands with the usage error code`() {
        assertThat(program(null).status(listOf("ending", "--help"))).isEqualTo(0)
        assertThat(program(null).status(listOf("refusing"))).isEqualTo(1)
        assertThat(program(null).status(listOf("dancing"))).isEqualTo(1)
    }
}
