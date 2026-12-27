package com.toasttab.entangler.evals

import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.objects
import com.toasttab.entangler.client.run
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText

internal data class Outcome(
    val code: Int,
    val output: String,
    val seconds: Double,
)

internal data class Timed(
    val at: Double,
    val event: JsonObject,
)

internal data class Ended(
    val events: List<Timed>,
    val seconds: Double,
    val exit: Int,
    val errors: String,
)

internal interface Machine {
    val environment: Map<String, String>

    val home: String

    val own: String

    fun now(): Instant

    fun load(): Double

    fun pause(time: Duration)

    fun run(command: List<String>, directory: Path?): Ran

    fun timed(command: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Outcome

    /**
     * The caller checks [limit] only when it reads a line of output. An agent that stops printing can leave the caller
     * waiting indefinitely.
     */
    fun session(words: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Ended

    fun again(arguments: List<String>, log: Path): () -> Int

    fun every(period: Duration, action: () -> Unit): AutoCloseable
}

internal fun Machine.succeed(command: List<String>, directory: Path?): String {
    val ran = run(command, directory)
    check(ran.status == 0) { "${command.joinToString(" ")} ended with ${ran.status}:\n${ran.errors}" }
    return ran.output
}

internal object Host : Machine {
    override val environment: Map<String, String> = System.getenv()
    override val home: String = System.getenv("HOME") ?: System.getProperty("user.home")
    override val own: String = ProcessHandle.current().pid().toString()

    override fun now(): Instant =
        Instant.now()

    override fun load(): Double =
        ManagementFactory.getOperatingSystemMXBean().systemLoadAverage

    override fun pause(time: Duration) =
        Thread.sleep(time)

    override fun run(command: List<String>, directory: Path?): Ran =
        run(command, directory, null)

    override fun timed(command: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Outcome {
        val started = Instant.now()
        val output = Files.createTempFile("evals", ".out")
        try {
            val process = builder(
                command,
                directory,
                environment
            ).redirectInput(NOTHING).redirectErrorStream(true).redirectOutput(output.toFile()).start()
            val ended = process.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)
            if (!ended) {
                process.destroyForcibly()
            }
            return Outcome(if (ended) process.exitValue() else TIMED_OUT, output.readText(), since(started))
        } finally {
            output.deleteIfExists()
        }
    }

    override fun session(words: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Ended {
        val started = Instant.now()
        val process = builder(words, directory, environment).redirectInput(NOTHING).start()
        val errors = CompletableFuture.supplyAsync { process.errorStream.readAllBytes().decodeToString() }
        val events = mutableListOf<Timed>()
        var killed = false
        process.inputStream.bufferedReader().use { reader ->
            for (line in reader.lineSequence()) {
                objects(sequenceOf(line)).forEach { events.add(Timed(since(started), it)) }
                if (since(started) > limit.toMillis() / MILLIS) {
                    killed = true
                    break
                }
            }
        }
        if (killed || !process.waitFor(GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
            killed = true
            process.destroyForcibly().waitFor()
        }
        return Ended(events, since(started), if (killed) KILLED else process.exitValue(), errors.get().takeLast(ERRORS_KEPT))
    }

    override fun again(arguments: List<String>, log: Path): () -> Int {
        val java = ProcessHandle.current().info().command().orElse("java")
        val command =
            listOf(java) + ManagementFactory.getRuntimeMXBean().inputArguments +
                listOf("-classpath", System.getProperty("java.class.path"), MAIN) +
                arguments
        val output = ProcessBuilder.Redirect.appendTo(log.toFile())
        return ProcessBuilder(command).redirectInput(NOTHING).redirectErrorStream(true).redirectOutput(output).start()::waitFor
    }

    override fun every(period: Duration, action: () -> Unit): AutoCloseable {
        val repeating =
            thread(isDaemon = true) {
                try {
                    while (true) {
                        action()
                        Thread.sleep(period)
                    }
                } catch (_: InterruptedException) {
                }
            }
        return AutoCloseable { repeating.interrupt() }
    }

    private fun builder(command: List<String>, directory: Path, environment: Map<String, String>): ProcessBuilder {
        val builder = ProcessBuilder(command).directory(directory.toFile())
        builder.environment().clear()
        builder.environment().putAll(environment)
        return builder
    }

    private fun since(started: Instant): Double =
        Duration.between(started, Instant.now()).toNanos() / NANOS
}

internal const val MAIN = "com.toasttab.entangler.evals.MainKt"

internal const val TIMED_OUT = 124

internal const val KILLED = -9
private val NOTHING = ProcessBuilder.Redirect.from(File("/dev/null"))
private val GRACE = Duration.ofSeconds(60)
private const val ERRORS_KEPT = 800
private const val NANOS = 1e9
private const val MILLIS = 1e3
