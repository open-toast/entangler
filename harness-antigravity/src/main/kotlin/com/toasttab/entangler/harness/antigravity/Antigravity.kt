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

package com.toasttab.entangler.harness.antigravity

import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Command
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.Hook
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.Layout
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.harness.Replacement
import com.toasttab.entangler.harness.Setup
import com.toasttab.entangler.harness.ToolCall
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path

/**
 * A harness for the Antigravity CLI (`agy`). All hooks are commands that run through the launcher. Antigravity has its
 * own hooks file and payload formats. Before a tool call, a hook can only allow or deny the call. The agent receives no
 * message at that point. After the call, Antigravity appends the hook's reply to the tool output. If a hook blocks a
 * stop, the turn continues with the reason as a message. Antigravity has no separate channel for the user, so the harness
 * skips user-only notices.
 */
class Antigravity : Harness {
    override val name = "agy"
    override val title = "Antigravity"
    override val hearsBeforeTools = false
    override val setup =
        Setup(
            directory = ".gemini/config",
            file = "hooks.json",
            owned = true,
            hooks =
            listOf(
                Hook(Moment.SESSION_START, null, Command(15)),
                Hook(Moment.PROMPT, null, Command(15), INVOCATION),
                Hook(Moment.BEFORE_TOOL, BEFORE_TOOLS, Command(30)),
                Hook(Moment.AFTER_TOOL, null, Command(5)),
                Hook(Moment.STOP, null, Command(60)),
            ),
            server = null,
            changed = "Antigravity: no additional setup. New sessions pick the hooks up.",
            layout = Layout.BY_NAME,
        )

    override fun event(payload: HookPayload): Event? {
        val sent = payload.raw?.let { decode(Sent.serializer(), it) } ?: return null
        val nested = sent.root != null && sent.conversation != null && sent.root != sent.conversation
        val moment = moment(sent, nested) ?: return null
        val call = sent.call?.let(::call) ?: ToolCall.Other
        val cwd = (sent.cwd?.takeIf { it.isNotEmpty() } ?: sent.workspaces.firstOrNull())?.let(Path::of)
        val resolve = { path: String -> (cwd?.resolve(path) ?: Path.of(path)).toAbsolutePath().normalize() }
        return Event(
            harness = this,
            moment = moment,
            session = (if (nested) sent.root else sent.conversation) ?: "unknown",
            agent = sent.conversation.takeIf { nested },
            cwd = cwd,
            tool = sent.call?.name,
            command = (call as? ToolCall.Shell)?.command,
            edited = written(call).map(resolve),
            read = (call as? ToolCall.Read)?.path?.let(resolve),
            held = sent.continued,
            running = null,
            listed = emptyList(),
            output = sent.result,
            proposed = { current -> proposed(call, current) },
        )
    }

    private fun moment(sent: Sent, nested: Boolean): Moment? =
        when (sent.event) {
            "SessionStart" -> Moment.SESSION_START.takeIf { !nested }
            INVOCATION -> Moment.PROMPT.takeIf { !nested && sent.invocation == 0 }
            "PreToolUse" -> Moment.BEFORE_TOOL
            "PostToolUse" -> Moment.AFTER_TOOL
            "Stop" -> (if (nested) Moment.SUBAGENT_STOP else Moment.STOP).takeIf { sent.ended == null || sent.ended == ENDED_ITSELF }
            else -> null
        }

    private fun call(called: Called): ToolCall {
        val input = called.args ?: return ToolCall.Other
        return when (called.name) {
            "run_command" -> ToolCall.Shell(decode(CommandInput.serializer(), input)?.command)
            "read_file" -> decode(FileInput.serializer(), input)?.path?.let(ToolCall::Read) ?: ToolCall.Other
            "write_file" -> decode(WriteInput.serializer(), input)?.call() ?: ToolCall.Other
            "edit_file" -> decode(EditInput.serializer(), input)?.call() ?: ToolCall.Other
            else -> ToolCall.Other
        }
    }

    private fun written(call: ToolCall): List<String> =
        when (call) {
            is ToolCall.Write -> listOf(call.path)
            is ToolCall.Edit -> listOf(call.path)
            is ToolCall.Change -> call.paths
            is ToolCall.Shell, is ToolCall.Read, ToolCall.Other -> emptyList()
        }

    private fun proposed(call: ToolCall, current: String?): String? =
        when (call) {
            is ToolCall.Write -> call.content
            is ToolCall.Edit -> call.replacements.fold(current) { text, replacement -> text?.let(replacement::apply) }
            is ToolCall.Change, is ToolCall.Shell, is ToolCall.Read, ToolCall.Other -> null
        }

    override fun reply(event: Event, answer: Answer): String {
        val advice = answer.advice
        val reply =
            when (event.moment) {
                Moment.SESSION_START, Moment.PROMPT -> advice?.let { Reply(injectSteps = listOf(Step(Message(it)))) }
                Moment.AFTER_TOOL -> advice?.let { Reply(overwriteResult = listOfNotNull(event.output, it).joinToString("\n\n")) }
                Moment.STOP, Moment.SUBAGENT_STOP -> answer.hold?.let { Reply(decision = "continue", reason = it) } ?: Reply(decision = "stop")
                Moment.BEFORE_TOOL -> null
            }
        return reply?.let { FORMAT.encodeToString(Reply.serializer(), it) } ?: NOTHING
    }

    private fun <T> decode(shape: DeserializationStrategy<T>, input: JsonObject): T? =
        try {
            FORMAT.decodeFromJsonElement(shape, input)
        } catch (_: SerializationException) {
            null
        }
}

@Serializable
private class Sent @SkippedByGeneratedSerializer constructor() {
    @SerialName("hookEventName")
    val event: String? = null

    @SerialName("conversationId")
    val conversation: String? = null

    @SerialName("rootConversationId")
    val root: String? = null

    val cwd: String? = null

    @SerialName("workspacePaths")
    val workspaces: List<String> = emptyList()

    @SerialName("toolCall")
    val call: Called? = null
    val result: String? = null

    @SerialName("invocationNum")
    val invocation: Int? = null

    @SerialName("terminationReason")
    val ended: String? = null

    @SerialName("continuationActive")
    val continued: Boolean = false
}

@Serializable
private class Called @SkippedByGeneratedSerializer constructor() {
    val name: String? = null
    val args: JsonObject? = null
}

@Serializable
private class CommandInput @SkippedByGeneratedSerializer constructor() {
    @SerialName("CommandLine")
    val command: String? = null
}

@Serializable
private class FileInput @SkippedByGeneratedSerializer constructor() {
    @SerialName("Path")
    val path: String? = null
}

@Serializable
private class WriteInput @SkippedByGeneratedSerializer constructor() {
    @SerialName("Path")
    private val path: String? = null

    @SerialName("Content")
    private val content: String? = null

    @SerialName("Append")
    private val append: Boolean = false

    fun call(): ToolCall? =
        when {
            path == null -> null
            content == null || append -> ToolCall.Change(listOf(path))
            else -> ToolCall.Write(path, content)
        }
}

@Serializable
private class EditInput @SkippedByGeneratedSerializer constructor() {
    @SerialName("Path")
    private val path: String? = null

    @SerialName("Target")
    private val target: String? = null

    @SerialName("Replacement")
    private val replacement: String? = null

    fun call(): ToolCall? =
        when {
            path == null -> null
            target == null || replacement == null -> ToolCall.Change(listOf(path))
            else -> ToolCall.Edit(path, listOf(Replacement(target, replacement)))
        }
}

@Serializable
private class Reply(
    val injectSteps: List<Step>? = null,
    val overwriteResult: String? = null,
    val decision: String? = null,
    val reason: String? = null,
)

@Serializable
private class Step(
    val systemMessage: Message
)

@Serializable
private class Message(
    val systemMessage: String
)

private const val INVOCATION = "PreInvocation"
private const val BEFORE_TOOLS = "write_file|edit_file|run_command"
private const val ENDED_ITSELF = "NO_TOOL_CALL"

private val FORMAT =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
    }
