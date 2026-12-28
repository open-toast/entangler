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

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Ran
import org.junit.jupiter.api.Test

private const val PS =
    "  PID  PPID ELAPSED  %CPU COMMAND\n" +
        "    1     0 9-01:02:03   0.0 /sbin/launchd\n" +
        "  200     1    10:00   1.5 claude -p /goal Do it. --model m\n" +
        "  201   200    00:05  99.0 /bin/zsh -c eval 'ls -la' \\< /dev/null\n" +
        "  300     1    01:00   3.0 /jdk/bin/java -Dgradle.user.home=/g/home-1 org.gradle.launcher.daemon.bootstrap.GradleDaemon 9.0\n" +
        "  301     1    01:00   3.0 /jdk/bin/java -Dgradle.user.home=/other org.gradle.launcher.daemon.bootstrap.GradleDaemon 9.0\n" +
        "broken line\n"

class ListingTest {
    @Test
    fun `parses each process's id, parent, time, CPU share and full command`() {
        val listing = listed(PS)

        assertThat(listing).hasSize(5)
        assertThat(listing[1]).isEqualTo(Listed("200", "1", "10:00", "1.5", "claude -p /goal Do it. --model m"))
        assertThat(listing[2].command).isEqualTo("/bin/zsh -c eval 'ls -la' \\< /dev/null")
    }

    @Test
    fun `lists processes from ps output`() {
        val machine = FakeMachine("/home/dev")
        machine.answer = { Ran(0, PS, "") }

        assertThat(processes(machine).map { it.pid }).containsExactly("1", "200", "201", "300", "301").inOrder()
        assertThat(machine.ran).containsExactly(listOf("ps", "-eo", "pid,ppid,etime,pcpu,command"))
    }

    @Test
    fun `reads the process working directory from lsof`() {
        val machine = FakeMachine("/home/dev")
        machine.answer = { Ran(0, "p200\nfcwd\nn/work/one\n", "") }

        assertThat(directoryOf(machine, "200")).contains("n/work/one")
        assertThat(machine.ran).containsExactly(listOf("lsof", "-a", "-p", "200", "-d", "cwd", "-Fn"))
    }

    @Test
    fun `selects Gradle daemons whose commands name one of the given homes`() {
        assertThat(daemons(listed(PS), listOf("/g/home-1", "/g/home-2"))).containsExactly("300")
        assertThat(daemons(listed(PS), emptyList())).isEmpty()
    }

    @Test
    fun `recognizes headless Claude Code and Codex sessions`() {
        assertThat(isSession("claude -p /goal Do it.")).isTrue()
        assertThat(isSession("/opt/codex exec --json --ephemeral")).isTrue()
        assertThat(isSession("claude --resume")).isFalse()
        assertThat(isSession("codex exec")).isFalse()
    }
}
