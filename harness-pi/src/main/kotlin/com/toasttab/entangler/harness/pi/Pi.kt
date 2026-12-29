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

package com.toasttab.entangler.harness.pi

import com.toasttab.entangler.harness.Command
import com.toasttab.entangler.harness.Hook
import com.toasttab.entangler.harness.HookHarness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.Layout
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.harness.Replacement
import com.toasttab.entangler.harness.Setup
import com.toasttab.entangler.harness.ToolCall
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Harness for pi, the terminal coding agent. pi has no configurable hooks. Installs an extension that runs the launcher
 * for each event with a hook-format payload and passes its output to the model. pi cannot give the model context before a
 * tool call. If the launcher refuses to stop, the extension uses the reason it returns to continue the run.
 */
class Pi : HookHarness() {
    override val name = "pi"
    override val title = "pi"
    override val hearsBeforeTools = false
    override val setup =
        Setup(
            directory = ".pi/agent",
            file = "extensions/entangler.ts",
            owned = true,
            hooks =
            listOf(
                Hook(Moment.SESSION_START, null, Command(15), "session_start"),
                Hook(Moment.PROMPT, null, Command(15), "before_agent_start"),
                Hook(Moment.BEFORE_TOOL, BEFORE_TOOLS, Command(30), "tool_call"),
                Hook(Moment.AFTER_TOOL, null, Command(5), "tool_result"),
                Hook(Moment.STOP, null, Command(60), "agent_before_settle"),
            ),
            server = null,
            changed = "pi: no additional setup. New sessions load the extension, and an open one does on /reload.",
            layout = Layout.WHOLE,
            content = EXTENSION,
        )

    override fun mark(payload: HookPayload): String? =
        payload.raw?.let { decode(Told.serializer(), it) }?.call

    override fun call(tool: String, input: JsonObject): ToolCall =
        when (tool) {
            "bash" -> shell(input)
            "read" -> decode(FileInput.serializer(), input)?.path?.let(ToolCall::Read) ?: ToolCall.Other
            "write" -> decode(WriteInput.serializer(), input)?.call() ?: ToolCall.Other
            "edit" -> decode(EditInput.serializer(), input)?.call() ?: ToolCall.Other
            else -> ToolCall.Other
        }
}

@Serializable
private class Told @SkippedByGeneratedSerializer constructor() {
    @SerialName("tool_use_id")
    val call: String? = null
}

@Serializable
private class FileInput @SkippedByGeneratedSerializer constructor() {
    val path: String? = null
}

@Serializable
private class WriteInput @SkippedByGeneratedSerializer constructor() {
    private val path: String? = null
    private val content: String? = null

    fun call(): ToolCall? =
        when {
            path == null -> null
            content == null -> ToolCall.Change(listOf(path))
            else -> ToolCall.Write(path, content)
        }
}

@Serializable
private class EditInput @SkippedByGeneratedSerializer constructor() {
    private val path: String? = null
    private val edits: List<Replaced>? = null

    fun call(): ToolCall? {
        val replacements = edits?.map { it.replacement() }
        return when {
            path == null -> null
            replacements.isNullOrEmpty() || null in replacements -> ToolCall.Change(listOf(path))
            else -> ToolCall.Edit(path, replacements.filterNotNull())
        }
    }
}

@Serializable
private class Replaced @SkippedByGeneratedSerializer constructor() {
    private val oldText: String? = null
    private val newText: String? = null

    fun replacement(): Replacement? =
        if (oldText != null && newText != null) Replacement(oldText, newText) else null
}

private const val BEFORE_TOOLS = "bash|write|edit"
private val EXTENSION = Pi::class.java.getResource("entangler.ts")!!.readText()
