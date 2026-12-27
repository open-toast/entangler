package com.toasttab.entangler.evals

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.text
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private val LONG = Duration.ofSeconds(30)

private fun shell(script: String): List<String> =
    listOf("/bin/sh", "-c", script)

class MachineTest {
    @Test
    fun `returns stdout on success and reports the exit status on failure`() {
        val machine = FakeMachine("/home/dev")
        machine.answer = { if (it.first() == "ok") Ran(0, "out", "") else Ran(2, "", "bad") }

        assertThat(machine.succeed(listOf("ok"), null)).isEqualTo("out")
        assertThat(
            assertThrows<IllegalStateException> {
                machine.succeed(listOf("no", "x"), null)
            }
        ).hasMessageThat().isEqualTo("no x ended with 2:\nbad")
    }

    @Test
    fun `provides the local home, process id, clock and load`() {
        assertThat(Host.home).isNotEmpty()
        assertThat(Host.own).isEqualTo(ProcessHandle.current().pid().toString())
        assertThat(Host.now().epochSecond).isGreaterThan(NOW)
        assertThat(Host.load()).isAtLeast(0.0)
    }

    @Test
    fun `runs the command in the specified directory`() {
        val directory = temporary()

        assertThat(Host.run(shell("pwd"), directory).output.trim()).isEqualTo(directory.toString())
        assertThat(Host.run(shell("echo no >&2; exit 4"), null)).isEqualTo(Ran(4, "", "no\n"))
    }

    @Test
    fun `runs with the given environment and returns exit status, combined output and elapsed time`() {
        val outcome = Host.timed(shell("echo \$GREETING; echo error >&2; exit 3"), temporary(), mapOf("GREETING" to "hello"), LONG)

        assertThat(outcome.code).isEqualTo(3)
        assertThat(outcome.output).isEqualTo("hello\nerror\n")
        assertThat(outcome.seconds).isGreaterThan(0.0)
    }

    @Test
    fun `terminates a command when it times out`() {
        val outcome = Host.timed(shell("echo started; exec sleep 30"), temporary(), emptyMap(), Duration.ofMillis(500))

        assertThat(outcome.code).isEqualTo(TIMED_OUT)
        assertThat(outcome.seconds).isLessThan(20.0)
    }

    @Test
    fun `closes session input and timestamps each JSON object in the output`() {
        val script =
            "cat; echo '{\"type\":\"a\"}'; echo not json; echo '[1]'; sleep 0.3; echo '{\"type\":\"b\"}'; " +
                "echo \"dir \$PWD \$NAMED\" >&2; exit 5"
        val directory = temporary()

        val ended = Host.session(shell(script), directory, mapOf("NAMED" to "yes"), LONG)

        assertThat(ended.events.map { it.event.text("type") }).containsExactly("a", "b").inOrder()
        assertThat(ended.events[1].at - ended.events[0].at).isAtLeast(0.25)
        assertThat(ended.seconds).isAtLeast(ended.events[1].at)
        assertThat(ended.exit).isEqualTo(5)
        assertThat(ended.errors).isEqualTo("dir $directory yes\n")
    }

    @Test
    fun `stops at the first event past the limit and keeps only the tail of stderr`() {
        val script = "printf '%0900d' 0 >&2; echo '{}'; sleep 0.4; echo '{}'; exec sleep 30"

        val ended = Host.session(shell(script), Path.of("/"), emptyMap(), Duration.ofMillis(200))

        assertThat(ended.events).hasSize(2)
        assertThat(ended.exit).isEqualTo(KILLED)
        assertThat(ended.seconds).isLessThan(20.0)
        assertThat(ended.errors).hasLength(800)
    }

    @Test
    fun `repeats the action in the background until closed`() {
        val twice = CountDownLatch(2)

        Host.every(Duration.ofMillis(10)) { twice.countDown() }.use {
            assertThat(twice.await(10, TimeUnit.SECONDS)).isTrue()
        }
    }

    @Test
    fun `pauses for the requested duration`() {
        val before = Host.now()

        Host.pause(Duration.ofMillis(50))

        assertThat(Duration.between(before, Host.now()).toMillis()).isAtLeast(40)
    }
}
