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

import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.TimedOut
import com.toasttab.entangler.client.objects
import com.toasttab.entangler.client.run
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal data class Outcome(
    val code: Int,
    val output: String,
    val seconds: Double,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class Timed(
    @EncodeDefault val at: Double = 0.0,
    @EncodeDefault val event: JsonObject = JsonObject(emptyMap()),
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

    fun fed(command: List<String>, directory: Path, environment: Map<String, String>, input: String, limit: Duration): Ran

    fun session(words: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Ended

    fun again(arguments: List<String>, log: Path): () -> Int

    fun every(period: Duration, action: () -> Unit): AutoCloseable
}

internal object Host : Machine {
    override val environment: Map<String, String> = System.getenv()
    override val home: String = System.getenv("HOME") ?: System.getProperty("user.home")
    override val own: String = ProcessHandle.current().pid().toString()

    @Suppress("ForbiddenMethodCall/clock")
    override fun now(): Instant =
        Instant.now()

    override fun load(): Double =
        ManagementFactory.getOperatingSystemMXBean().systemLoadAverage

    override fun pause(time: Duration) =
        Thread.sleep(time)

    override fun run(command: List<String>, directory: Path?): Ran =
        run(command, directory, null)

    override fun timed(command: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Outcome {
        val started = now()
        return try {
            val ran = run(command, directory, limit, environment = environment, merged = true)
            Outcome(ran.status, ran.output, since(started))
        } catch (ended: TimedOut) {
            Outcome(TIMED_OUT, ended.output, since(started))
        }
    }

    override fun fed(command: List<String>, directory: Path, environment: Map<String, String>, input: String, limit: Duration): Ran =
        try {
            run(command, directory, limit, input, environment)
        } catch (ended: TimedOut) {
            Ran(TIMED_OUT, ended.output, "")
        }

    override fun session(words: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Ended =
        session(words, directory, environment, GRACE) { end ->
            CompletableFuture.runAsync({ end() }, CompletableFuture.delayedExecutor(limit.toMillis(), TimeUnit.MILLISECONDS))
        }

    internal fun session(
        words: List<String>,
        directory: Path,
        environment: Map<String, String>,
        grace: Duration,
        overdue: (() -> Unit) -> Future<*>
    ): Ended {
        val started = now()
        val process = builder(words, directory, environment).redirectInput(NOTHING).start()
        val errors = CompletableFuture.supplyAsync { process.errorStream.readAllBytes().decodeToString() }
        val events = mutableListOf<Timed>()
        val killed = AtomicBoolean()

        fun end() {
            killed.set(true)
            process.descendants().forEach { it.destroyForcibly() }
            // Calling Process.destroyForcibly closes the streams and discards unread agent output.
            process.toHandle().destroyForcibly()
        }
        val ending = overdue(::end)
        try {
            process.inputStream.bufferedReader().use { reader ->
                for (line in reader.lineSequence()) {
                    objects(sequenceOf(line)).forEach { events.add(Timed(since(started), it)) }
                    if (killed.get()) {
                        break
                    }
                }
            }
            if (!killed.get() && !process.waitFor(grace.toMillis(), TimeUnit.MILLISECONDS)) {
                end()
            }
        } finally {
            ending.cancel(false)
        }
        process.waitFor()
        return Ended(events, since(started), if (killed.get()) KILLED else process.exitValue(), errors.get().takeLast(ERRORS_KEPT))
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
        Duration.between(started, now()).toNanos() / NANOS
}

internal const val MAIN = "com.toasttab.entangler.evals.MainKt"

internal const val TIMED_OUT = 124

internal const val KILLED = -9
private val NOTHING = ProcessBuilder.Redirect.from(File("/dev/null"))
private val GRACE = Duration.ofSeconds(60)
private const val ERRORS_KEPT = 800
private const val NANOS = 1e9
