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

package com.toasttab.entangler.harness.devin

import com.toasttab.entangler.harness.Command
import com.toasttab.entangler.harness.Hook
import com.toasttab.entangler.harness.HookHarness
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.harness.Setup
import kotlinx.serialization.json.JsonObject

/**
 * Devin's hook harness. Devin supports only command and prompt hooks, so every hook runs through the launcher.
 *
 * The local CLI and Desktop read user hooks from `~/.config/devin/config.json`. Cloud sessions read the same definitions from a
 * plugin's `hooks.json`.
 *
 * To block a stop, the harness returns `decision: block` with a reason.
 */
class Devin : HookHarness() {
    override val name = "devin"
    override val title = "Devin"
    override val setup =
        Setup(
            directory = ".config/devin",
            file = "config.json",
            owned = false,
            hooks =
            listOf(
                Hook(Moment.SESSION_START, null, Command(15, PROJECT_DIRECTORY)),
                Hook(Moment.PROMPT, null, Command(15, PROJECT_DIRECTORY)),
                Hook(Moment.BEFORE_TOOL, BEFORE_TOOLS, Command(30, PROJECT_DIRECTORY)),
                Hook(Moment.AFTER_TOOL, null, Command(5, PROJECT_DIRECTORY)),
                Hook(Moment.STOP, null, Command(60, PROJECT_DIRECTORY)),
            ),
            server = null,
            changed = "Devin: no additional setup. New sessions pick the hooks up.",
        )

    override val shell = "exec"

    override fun workdir(tool: String, input: JsonObject): String? =
        if (tool == shell) input.text("workdir") else null

    override fun written(tool: String, input: JsonObject): List<String> =
        if (tool in EDITORS) listOfNotNull(input.text("file_path")) else emptyList()

    override fun read(tool: String, input: JsonObject): String? =
        if (tool == "read") input.text("file_path") else null

    override fun proposed(tool: String, input: JsonObject, current: String?): String? =
        when (tool) {
            "write" -> input.text("content")
            "edit" -> current?.let { replace(it, input) }
            "MultiEdit" -> input.objects("edits").fold(current) { text, edit -> text?.let { replace(it, edit) } }
            else -> null
        }

    private fun replace(text: String, edit: JsonObject): String? {
        val old = edit.text("old_string") ?: return null
        val new = edit.text("new_string") ?: return null
        return when {
            old !in text -> null
            edit.flag("replace_all") -> text.replace(old, new)
            else -> text.replaceFirst(old, new)
        }
    }
}

private const val PROJECT_DIRECTORY = "DEVIN_PROJECT_DIR"
private val EDITORS = setOf("edit", "write", "MultiEdit")
private const val BEFORE_TOOLS = "^(edit|write|MultiEdit|exec)$"
