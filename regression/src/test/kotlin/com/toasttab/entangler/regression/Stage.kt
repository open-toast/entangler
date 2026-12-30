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

import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.run
import com.toasttab.entangler.log.LoggedEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ClosedChannelException
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.writeText

private const val END = "\u001E\n"
private const val SOURCES = "app/src/main/kotlin/com/example/todo"

internal const val MANIFEST = "<manifest>\n</manifest>\n"

internal const val BUILD_SCRIPT = "plugins {\n}\n"

private fun brief(path: Path): Path =
    listOf(path.toAbsolutePath(), Path.of("").toAbsolutePath().relativize(path.toAbsolutePath())).minBy { it.toString().length }

private fun script(file: Path, body: String): Path {
    file.parent.createDirectories()
    file.writeText("#!/bin/sh\n$body\n")
    file.toFile().setExecutable(true)
    return file
}

internal class Heard(
    val name: String,
    val session: String,
    val directory: String,
    val command: String?,
)

internal class Stage(
    root: Path,
    gradle: String = ""
) : AutoCloseable {
    private val home = root.resolve("home")
    private val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    private val requests = CopyOnWriteArrayList<String>()

    val sdk: Path = root.resolve("sdk").createDirectories()

    val claude: Path = root.resolve("claude").createDirectories()

    val installation = Installation(home, brief(root.resolve("s")), home.resolve("logs/events.jsonl"), 47999)

    val site =
        Site(
            installation,
            System.getenv() +
                mapOf(
                    "ANDROID_HOME" to sdk.toString(),
                    "CLAUDE_CONFIG_DIR" to claude.toString(),
                    "GIT_CONFIG_GLOBAL" to "/dev/null",
                    "GIT_CONFIG_SYSTEM" to "/dev/null",
                ),
            root.toString()
        )

    val main: Path = home.resolve("var/regression/todo")

    val worktree: Path = home.resolve("var/regression/todo-work")

    @Volatile
    var replying: (String) -> String = { "" }

    init {
        script(installation.launcher, "echo \"$*\" >> \"$0.asked\"\nif [ -f \"$0.$1\" ]; then cat \"$0.$1\"; fi")
        says("mode", "mode: on\n")
        val fixture = home.resolve("regression/todo")
        script(fixture.resolve("gradlew"), "echo \"$*\" >> gradlew.asked\n$gradle")
        fixture.resolve(".gitignore").writeText("*.asked\nlocal.properties\n")
        fixture.resolve("app/build.gradle.kts").also { it.parent.createDirectories() }.writeText(BUILD_SCRIPT)
        fixture.resolve("$SOURCES/TaskFormatter.kt").also { it.parent.createDirectories() }.writeText("package com.example.todo\n")
        fixture.resolve("app/src/main/AndroidManifest.xml").writeText(MANIFEST)
        fixture.resolve("app/src/main/res/values/strings.xml").also { it.parent.createDirectories() }.writeText("<resources/>\n")
        home.resolve("logs").createDirectories()
        server.bind(UnixDomainSocketAddress.of(installation.socket))
        Thread.ofVirtual().start(::serve)
    }

    fun says(word: String, text: String) {
        installation.launcher.resolveSibling("entangle.$word").writeText(text)
    }

    fun asked(): List<String> =
        installation.launcher.resolveSibling("entangle.asked").readLines()

    fun built(): List<String> =
        worktree.resolve("gradlew.asked").takeIf { it.exists() }?.readLines().orEmpty()

    fun logged(vararg events: LoggedEvent) {
        installation.events.writeText(events.joinToString("") { it.line() + "\n" })
    }

    fun heard(): List<Heard> =
        requests.map { request ->
            val event = Json.parseToJsonElement(request.substringAfter("\n")).jsonObject
            val input = event["tool_input"] as? JsonObject
            Heard(event.word("hook_event_name"), event.word("session_id"), event.word("cwd"), input?.word("command"))
        }

    fun changed(): String =
        run(listOf("git", "-C", worktree.toString(), "status", "--porcelain")).output

    private fun JsonObject.word(key: String): String =
        get(key)?.jsonPrimitive?.content.orEmpty()

    private fun serve() {
        try {
            while (true) {
                server.accept().use { channel ->
                    val request = Channels.newInputStream(channel).readAllBytes().decodeToString().removePrefix("ASK ")
                    requests += request
                    val reply = ByteBuffer.wrap((replying(request) + END).toByteArray())
                    while (reply.hasRemaining()) {
                        channel.write(reply)
                    }
                }
            }
        } catch (_: ClosedChannelException) {
            return
        }
    }

    override fun close() {
        server.close()
    }
}
