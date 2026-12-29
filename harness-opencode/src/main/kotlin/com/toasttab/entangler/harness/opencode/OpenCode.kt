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

package com.toasttab.entangler.harness.opencode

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
 * Harness for OpenCode, the coding agent. OpenCode has no configurable hooks. Installs a plugin that runs the launcher for
 * each hook with a hook-format payload and passes its output to the model. OpenCode cannot give the model context before a
 * tool call. If the launcher refuses to stop, the plugin uses the reason it returns to continue the session. The plugin
 * reports each nested session as a subagent of the session that started it.
 */
class OpenCode : HookHarness() {
    override val name = "opencode"
    override val title = "OpenCode"
    override val hearsBeforeTools = false
    override val setup =
        Setup(
            directory = ".config/opencode",
            file = "plugins/entangler.ts",
            owned = true,
            hooks =
            listOf(
                Hook(Moment.SESSION_START, null, Command(15), PROMPT),
                Hook(Moment.PROMPT, null, Command(15), PROMPT),
                Hook(Moment.BEFORE_TOOL, BEFORE_TOOLS, Command(30), "execute.before"),
                Hook(Moment.AFTER_TOOL, null, Command(5), "execute.after"),
                Hook(Moment.STOP, null, Command(60), IDLE),
                Hook(Moment.SUBAGENT_STOP, null, Command(60), IDLE),
            ),
            server = null,
            changed = "OpenCode: no additional setup. A running OpenCode server loads the plugin when it is restarted.",
            layout = Layout.WHOLE,
            content = PLUGIN,
        )

    override fun mark(payload: HookPayload): String? =
        payload.raw?.let { decode(Told.serializer(), it) }?.call

    override fun call(tool: String, input: JsonObject): ToolCall =
        when (tool) {
            "shell" -> decode(ShellInput.serializer(), input)?.call() ?: ToolCall.Shell(null)
            "read" -> decode(FileInput.serializer(), input)?.path?.let(ToolCall::Read) ?: ToolCall.Other
            "write" -> decode(WriteInput.serializer(), input)?.call() ?: changed(input)
            "edit" -> decode(EditInput.serializer(), input)?.call() ?: changed(input)
            else -> ToolCall.Other
        }

    private fun changed(input: JsonObject): ToolCall =
        decode(FileInput.serializer(), input)?.path?.let { ToolCall.Change(listOf(it)) } ?: ToolCall.Other
}

@Serializable
private class Told @SkippedByGeneratedSerializer constructor() {
    @SerialName("tool_use_id")
    val call: String? = null
}

@Serializable
private class ShellInput @SkippedByGeneratedSerializer constructor() {
    private val command: String? = null
    private val workdir: String? = null

    fun call(): ToolCall =
        ToolCall.Shell(command, workdir?.takeIf { it.startsWith('/') })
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
    private val oldString: String? = null
    private val newString: String? = null
    private val replaceAll: Boolean? = null

    fun call(): ToolCall? =
        when {
            path == null -> null
            oldString == null || newString == null -> ToolCall.Change(listOf(path))
            else -> ToolCall.Edit(path, listOf(Replacement(oldString, newString, replaceAll ?: false)))
        }
}

private const val PROMPT = "prompt"
private const val IDLE = "experimental.idle"
private const val BEFORE_TOOLS = "shell|write|edit"
private val PLUGIN = OpenCode::class.java.getResource("entangler.ts")!!.readText()
