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

package com.toasttab.entangler.harness

import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path

/**
 * A base class for harnesses that use Claude Code's hook format. Subclasses describe what each tool
 * does.
 */
abstract class HookHarness : Harness {
    protected abstract fun call(tool: String, input: JsonObject): ToolCall

    protected open val holdsWithContext = false

    protected open fun mark(payload: HookPayload): String? =
        null

    protected fun toolCall(payload: HookPayload): String? =
        payload.raw?.let { decode(Called.serializer(), it) }?.id

    protected fun <T> decode(shape: DeserializationStrategy<T>, input: JsonObject): T? =
        try {
            FORMAT.decodeFromJsonElement(shape, input)
        } catch (_: SerializationException) {
            null
        }

    protected fun shell(input: JsonObject): ToolCall =
        decode(ShellInput.serializer(), input)?.let { ToolCall.Shell(it.command) } ?: ToolCall.Shell(null)

    protected fun read(input: JsonObject): ToolCall =
        path(input)?.let(ToolCall::Read) ?: ToolCall.Other

    protected fun write(input: JsonObject): ToolCall {
        val written = decode(WriteInput.serializer(), input)
        return if (written?.path != null && written.content != null) ToolCall.Write(written.path, written.content) else change(input)
    }

    protected fun edit(input: JsonObject): ToolCall {
        val edited = decode(EditInput.serializer(), input)
        val replacement = edited?.replacement()
        return if (edited?.path != null && replacement != null) ToolCall.Edit(edited.path, listOf(replacement)) else change(input)
    }

    protected fun multiEdit(input: JsonObject): ToolCall {
        val edited = decode(MultiEditInput.serializer(), input)
        val replacements = edited?.edits?.map { it.replacement() }
        return if (edited?.path != null && replacements != null && null !in replacements) {
            ToolCall.Edit(edited.path, replacements.filterNotNull())
        } else {
            change(input)
        }
    }

    private fun change(input: JsonObject): ToolCall =
        path(input)?.let { ToolCall.Change(listOf(it)) } ?: ToolCall.Other

    private fun path(input: JsonObject): String? =
        decode(FileInput.serializer(), input)?.path

    @Suppress("NoRawJson")
    final override fun event(payload: HookPayload): Event? {
        val moment = MOMENTS[payload.hookEventName ?: payload.event] ?: return null
        val tool = payload.toolName
        val input = payload.toolInput as? JsonObject
        val call = if (tool != null && input != null) call(tool, input) else ToolCall.Other
        val cwd = ((call as? ToolCall.Shell)?.directory ?: payload.cwd)?.let(Path::of)
        val resolve = { path: String -> (cwd?.resolve(path) ?: Path.of(path)).toAbsolutePath().normalize() }
        return Event(
            harness = this,
            moment = moment,
            session = payload.sessionId ?: unnamedSession(name, payload.cwd?.let(Path::of)),
            agent = payload.agentId,
            cwd = cwd,
            tool = tool,
            command = (call as? ToolCall.Shell)?.command,
            edited = written(call).map(resolve),
            read = (call as? ToolCall.Read)?.path?.let(resolve),
            held = payload.stopHookActive,
            running =
            payload.backgroundTasks
                ?.filter { it.type == "subagent" && (it.status ?: "running") == "running" }
                ?.mapNotNullTo(mutableSetOf()) { it.id },
            listed = payload.backgroundTasks.orEmpty().map { "${it.type}:${it.status}:${it.id}" },
            mark = mark(payload),
            proposed = { current -> proposed(call, current) },
        )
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

    final override fun reply(event: Event, answer: Answer): String {
        val context = if (holdsWithContext) answer.hold ?: answer.advice else answer.advice
        val output =
            when {
                answer.hold != null && !holdsWithContext -> HookReply(decision = "block", reason = answer.hold)
                context != null -> HookReply(hookSpecificOutput = HookOutput(event.moment.label, context))
                else -> HookReply()
            }
        return output.copy(systemMessage = answer.notice).print()
    }
}

@Serializable
private class Called @SkippedByGeneratedSerializer constructor() {
    @SerialName("tool_use_id")
    val id: String? = null
}

@Serializable
private class ShellInput @SkippedByGeneratedSerializer constructor() {
    val command: String? = null
}

@Serializable
private class FileInput @SkippedByGeneratedSerializer constructor() {
    @SerialName("file_path")
    val path: String? = null
}

@Serializable
private class WriteInput @SkippedByGeneratedSerializer constructor() {
    @SerialName("file_path")
    val path: String? = null
    val content: String? = null
}

@Serializable
private class EditInput @SkippedByGeneratedSerializer constructor() {
    @SerialName("file_path")
    val path: String? = null

    @SerialName("old_string")
    private val old: String? = null

    @SerialName("new_string")
    private val new: String? = null

    @SerialName("replace_all")
    private val all: Boolean = false

    fun replacement(): Replacement? =
        if (old != null && new != null) Replacement(old, new, all) else null
}

@Serializable
private class MultiEditInput @SkippedByGeneratedSerializer constructor() {
    @SerialName("file_path")
    val path: String? = null
    val edits: List<EditInput> = emptyList()
}

private val MOMENTS = Moment.entries.associateBy { it.label }
