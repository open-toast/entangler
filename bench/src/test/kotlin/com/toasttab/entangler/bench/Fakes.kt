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

import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.Worker
import com.toasttab.entangler.client.refusal
import com.toasttab.entangler.harness.HookPayload
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

internal const val STATUS =
    "pid 4242, up 1 s, port 47915, mode ON, build b14a2e9\n" +
        "java 27, G1 Young Generation 3 collections 12 ms, G1 Concurrent GC 0 collections 0 ms, G1 Old Generation 1 collections 30 ms\n" +
        "sessions 0, MCP connections 0, analyzers [lint, detekt-tr, detekt, buf, spotless], 0 jobs under way\n" +
        "heap 23 MB used of 4096 MB committed, metaspace 7 MB, threads 0\n"

internal val LISTING =
    """
    jdk.ExecutionSample {
      startTime = 01:24:07.022 (2026-12-27)
      sampledThread = "analysis-1" (javaThreadId = 12)
      state = "STATE_RUNNABLE"
      stackTrace = [
        com.example.lint.checks.ApiDetector.visit(Node) line: 10
        com.example.LintTool.analyze(File) line: 20
        java.lang.Thread.run() line: 1527
      ]
    }

    jdk.NativeMethodSample {
      sampledThread = "analysis-2" (javaThreadId = 13)
      stackTrace = [
        java.io.FileInputStream.readBytes(byte[], int, int)
        com.example.LintTool.analyze(File) line: 20
        java.lang.Thread.run() line: 1527
      ]
    }

    jdk.ExecutionSample {
      sampledThread = "analysis-1" (javaThreadId = 12)
      stackTrace = [
        com.example.rules.LongMethod${'$'}Visitor.visit(Node) line: 3
        com.example.DetektTool.analyze(File) line: 5
        java.lang.Thread.run() line: 1527
      ]
    }

    jdk.ExecutionSample {
      sampledThread = "main" (javaThreadId = 1)
      stackTrace = [
        com.example.Main.main(String[]) line: 1
      ]
    }

    jdk.GCPhasePause {
      name = "pause"
    }
    """.trimIndent()

internal fun analysis(analyzer: String, outcome: String = "OK", cached: Boolean = false, found: String = "[]", note: String? = null,): String =
    """{"analyzer": "$analyzer", "outcome": "$outcome", "cached": $cached, "runMicros": 2000, "totalMicros": 3000, """ +
        """"note": ${note?.let { "\"$it\"" }}, "found": $found}"""

internal fun reply(vararg analyses: String): String =
    """{"analyses": [${analyses.joinToString()}]}"""

internal class FakeExchange : Exchange {
    val sent = mutableListOf<String>()
    var closed = false

    override fun exchange(line: String): String {
        sent += line
        return "{}"
    }

    override fun close() {
        closed = true
    }
}

@Suppress("NoRawJson")
internal fun HookPayload.input(): JsonObject =
    toolInput as JsonObject

internal class FakeTime : Time {
    private val now = AtomicLong()
    val pauses: MutableList<Duration> = Collections.synchronizedList(mutableListOf())
    var paused: (Duration) -> Unit = {}

    override fun nanos(): Long =
        now.get()

    override fun pause(time: Duration) {
        if (time.isPositive) {
            pauses += time
            pass(time)
            paused(time)
        }
    }

    fun pass(time: Duration) {
        now.addAndGet(time.toNanos())
    }
}

internal class FakeWorker(
    val home: Path
) {
    val checked: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    val ran: MutableList<List<String>> = Collections.synchronizedList(mutableListOf())
    val inputs: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val posted: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val exchange = FakeExchange()
    val time = FakeTime()
    var started = 0
    var telling = true
    var checkTakes: Duration = Duration.ofMillis(10)

    @Volatile
    var status = STATUS
    var answer: (path: String, content: String) -> String = { _, _ -> reply(analysis("detekt"), analysis("spotless")) }
    var runs: (List<String>) -> Ran = ::machine
    private val installation = Installation(home, home.resolve("run/worker.sock"), home.resolve("logs/events.jsonl"), 47915)
    val client =
        Client(
            installation = installation,
            time = time,
            ask = ::ask,
            start = { started++ },
            requireTelling = ::requireTelling,
            eventsOf = Worker(installation)::eventsOf,
            runner = ::run,
            http = { _, body -> posted += body },
            connect = { exchange },
        )

    init {
        installation.events.parent.createDirectories().resolve("events.jsonl").writeText("")
    }

    fun files(vararg names: String): Path {
        val worktree = home.resolve("worktree").createDirectories()
        names.forEach { name -> worktree.resolve(name).also { it.parent.createDirectories() }.writeText("// $name\n") }
        home.resolve("files.txt").writeText(names.joinToString("\n", postfix = "\n"))
        return worktree
    }

    fun inStep(sessions: Int, each: Duration, mark: String) {
        val together = CyclicBarrier(sessions) { time.pass(each) }
        val answering = answer
        checkTakes = Duration.ZERO
        answer = { path, content ->
            if (mark in content) {
                together.await()
            }
            answering(path, content)
        }
    }

    private fun requireTelling() {
        started++
        if (!telling) {
            throw refusal("the worker's mode is 'off': run `bin/entangle mode on` first")
        }
    }

    private fun ask(request: String): String {
        if (request.startsWith("CMD status")) {
            return status
        }
        val header = request.substringBefore("\n").split(" ", limit = 3)
        check(header[0] == "CHECK") { "unexpected request $request" }
        val content = request.substringAfter("\n")
        check(header[1].toInt() == content.toByteArray().size) { "the request's length is not its content's" }
        checked += header[2] to content
        val reply = answer(header[2], content)
        time.pass(checkTakes)
        return reply
    }

    private fun run(command: List<String>, directory: Path?, input: String): Ran {
        check(directory == null || Files.isDirectory(directory)) { "$directory is no directory" }
        ran += command
        inputs += input
        return runs(command)
    }
}

internal fun machine(command: List<String>): Ran =
    Ran(
        0,
        when {
            "rss=" in command -> "2048\n"
            "time=" in command -> "0:01.00\n"
            "comm=" in command -> "/jdk/bin/java\n"
            "Compiler.codecache" in command -> "CodeCache: size=245760Kb, used=116543Kb, max_used=120000Kb, free=129217Kb\n"
            "--show-toplevel" in command -> "/checkout\n"
            else -> ""
        },
        "",
    )
