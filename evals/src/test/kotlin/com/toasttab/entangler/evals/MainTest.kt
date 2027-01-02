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

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories

class MainTest {
    @TempDir
    lateinit var given: Path

    private fun temporary(): Path =
        given.toRealPath().resolve("evals").createDirectories()

    private fun help(vararg words: String): String {
        val home = temporary()
        return evals(FakeMachine(home.toString()), places(home)).test(words.toList() + "--help").stdout
    }

    @Test
    fun `project is the only top-level command`() {
        val commands = help().substringAfter("Commands:").lines().mapNotNull { Regex("^  (\\w+) ").find(it)?.groupValues?.get(1) }

        assertThat(commands).containsExactly("project")
    }

    @Test
    fun `lists all project subcommands in help`() {
        val commands = help("project").substringAfter("Commands:").lines().mapNotNull { Regex("^  (\\w+) ").find(it)?.groupValues?.get(1) }

        assertThat(commands).containsExactly("run", "report", "quality", "homes", "steps", "stop", "watch").inOrder()
    }
}
