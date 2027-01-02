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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.list
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.cli.Install
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.Layout
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.harness.Setup
import com.toasttab.entangler.harness.antigravity.Antigravity
import com.toasttab.entangler.harness.claude.ClaudeCode
import com.toasttab.entangler.harness.codex.Codex
import com.toasttab.entangler.harness.devin.Devin
import com.toasttab.entangler.harness.opencode.OpenCode
import com.toasttab.entangler.harness.pi.Pi
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val EXISTING =
    """{
  "permissions": {
    "allow": [
      "Bash(ls)"
    ]
  },
  "hooks": {
    "PostToolUse": [
      {
        "matcher": "Write",
        "hooks": [
          {
            "type": "command",
            "command": "/other/tool"
          }
        ]
      }
    ]
  }
}
"""
private const val URL = "http://127.0.0.1:47912/hook/claude"
private const val LAUNCHED = "~/.entangler/bin/entangle hook"
private val CLAUDE = ClaudeCode()
private val CODEX = Codex()
private val DEVIN = Devin()
private val AGY = Antigravity()
private val OPENCODE = OpenCode()
private val PI = Pi()
private const val EXTENSION = "// Written by entangler.\nexport default 1;\n"

private object Extended : Harness {
    override val name = "extended"
    override val title = "Extended"
    override val setup =
        Setup(".extended/agent", "extensions/entangler.ts", true, emptyList(), null, "Extended: reload.", Layout.WHOLE, EXTENSION)

    override fun event(payload: HookPayload): Event? =
        null

    override fun reply(event: Event, answer: Answer): String =
        NOTHING
}

private val HARNESSES = listOf(CLAUDE, CODEX, DEVIN, AGY, OPENCODE, PI, Extended)

class InstallTest(
    @TempDir temporary: Path
) {
    private val base: Path = temporary.resolve("install").createDirectories().toRealPath()
    private val user = base.resolve("user")
    private val tool = base.resolve("tool").createDirectories()
    private val install = Install(homeAt(tool), user, HARNESSES)
    private val settings = user.resolve(".claude/settings.json")
    private val second = user.resolve(".claude-second/settings.json")
    private val codexHooks = user.resolve(".codex/hooks.json")
    private val codexConfig = user.resolve(".codex/config.toml")
    private val devinConfig = user.resolve(".config/devin/config.json")
    private val agyHooks = user.resolve(".gemini/config/hooks.json")
    private val openCodePlugin = user.resolve(".config/opencode/plugins/entangler.ts")
    private val piExtension = user.resolve(".pi/agent/extensions/entangler.ts")
    private val extension = user.resolve(".extended/agent/extensions/entangler.ts")
    private val link = user.resolve(".entangler")

    init {
        val directories =
            listOf(".claude", ".claude-second", ".claude2", ".codex", ".config/devin", ".gemini/config", ".config/opencode", ".pi/agent")
        (directories + ".extended/agent").forEach {
            user.resolve(it).createDirectories()
        }
    }

    private fun occurrences(file: Path, text: String): Int =
        Regex(Regex.escape(text)).findAll(file.readText()).count()

    @Test
    fun `adds hooks to every claude installation and preserves existing settings`() {
        settings.writeText(EXISTING)

        install.install(CLAUDE)

        val written = settings.readText()
        assertThat(written).contains("/other/tool")
        assertThat(written).contains("Bash(ls)")
        assertThat(written).contains("\"$URL\"")
        assertThat(written).contains("$LAUNCHED claude")
        assertThat(written).contains("Edit|Write|MultiEdit|Bash")
        assertThat(second.readText()).contains("\"$URL\"")
        assertThat(user.resolve(".claude2/settings.json").exists()).isFalse()
    }

    @Test
    fun `writes settings without a token or installation path`() {
        install.install(CLAUDE)
        install.install(CODEX)

        listOf(settings, codexHooks, codexConfig).forEach { assertThat(it.readText()).doesNotContain(base.toString()) }
        assertThat(occurrences(settings, "/hook/claude\"")).isEqualTo(4)
    }

    @Test
    fun `points the hook link at this installation even if it pointed elsewhere`() {
        Files.createSymbolicLink(link, base.resolve("elsewhere"))

        assertThat(install.link()).isNull()

        assertThat(Files.readSymbolicLink(link)).isEqualTo(tool)
    }

    @Test
    fun `rejects a directory at the link path unless it's this installation`() {
        link.createDirectories()

        assertThat(install.link()).contains("in the way")
        assertThat(Install(homeAt(link), user, HARNESSES).link()).isNull()
    }

    @Test
    fun `installing twice does not duplicate handlers`() {
        install.install(CLAUDE)
        install.install(CLAUDE)

        assertThat(occurrences(settings, URL)).isEqualTo(4)
        assertThat(occurrences(settings, "$LAUNCHED claude")).isEqualTo(2)
    }

    @Test
    fun `uninstall restores settings byte for byte and removes the link`() {
        settings.writeText(EXISTING)
        install.link()
        install.install(CLAUDE)
        install.install(CODEX)

        install.remove()

        assertThat(settings.readText()).isEqualTo(EXISTING)
        assertThat(Files.isSymbolicLink(link)).isFalse()
    }

    @Test
    fun `keeps another program's hook with a similar address during install and removal`() {
        val theirs = "http://127.0.0.1:9000/proxy/hook/claude"
        settings.writeText(
            EXISTING.replace(
                "\"type\": \"command\",\n            \"command\": \"/other/tool\"",
                "\"type\": \"http\",\n            \"url\": \"$theirs\""
            )
        )
        val before = settings.readText()

        install.install(CLAUDE)
        assertThat(settings.readText()).contains(theirs)
        install.remove()

        assertThat(settings.readText()).isEqualTo(before)
    }

    @Test
    fun `uninstall preserves links to other installations`() {
        Files.createSymbolicLink(link, base.resolve("elsewhere"))

        install.remove()

        assertThat(Files.isSymbolicLink(link)).isTrue()
    }

    @Test
    fun `refresh rewrites only installed harnesses`() {
        install.install(CLAUDE)
        settings.writeText(settings.readText().replace("47912", "1"))

        install.refresh()

        assertThat(settings.readText()).contains("\"$URL\"")
        assertThat(Files.readSymbolicLink(link)).isEqualTo(tool)
        assertThat(codexHooks.exists()).isFalse()
    }

    @Test
    fun `refresh leaves settings without handlers unchanged`() {
        settings.writeText(EXISTING)

        assertThat(install.refresh()).isEqualTo("")

        assertThat(settings.readText()).isEqualTo(EXISTING)
        assertThat(link.exists()).isFalse()
    }

    @Test
    fun `claude install says no action is needed for new hooks and stays silent for unchanged hooks`() {
        assertThat(install.install(CLAUDE)).contains("no additional setup")
        assertThat(install.install(CLAUDE)).doesNotContain("no additional setup")
    }

    @Test
    fun `codex install prompts for trust only when hooks are new or changed`() {
        assertThat(install.install(CODEX)).contains("until you trust them")
        assertThat(install.install(CODEX)).doesNotContain("until you trust them")
        codexHooks.writeText(codexHooks.readText().replace(LAUNCHED, "/somewhere/bin/entangle hook"))
        assertThat(install.install(CODEX)).contains("until you trust them")
    }

    @Test
    fun `adds a subagent stop hook for Claude Code and preserves Codex hooks`() {
        install.install(CLAUDE)
        install.install(CODEX)

        val claude = parseObject(settings.readText())!!.obj("hooks")!!
        val codex = parseObject(codexHooks.readText())!!.obj("hooks")!!

        assertThat(claude.list("SubagentStop").toString()).contains(URL)
        assertThat(codex.keys).containsExactly("SessionStart", "UserPromptSubmit", "PreToolUse", "PostToolUse", "Stop")
    }

    @Test
    fun `installs and removes hooks and a server entry in the codex home directory`() {
        codexConfig.writeText("model = \"x\"\n")

        install.install(CODEX)

        assertThat(codexHooks.readText()).contains("\"mcp_tool\"")
        assertThat(codexHooks.readText()).contains("$LAUNCHED codex")
        assertThat(codexConfig.readText()).contains("[mcp_servers.entangler]")
        assertThat(codexConfig.readText()).contains("exec ~/.entangler/bin/entangle-mcp")
        install.remove()
        assertThat(codexConfig.readText()).isEqualTo("model = \"x\"\n")
        assertThat(codexHooks.exists()).isFalse()
    }

    @Test
    fun `codex hook fills the worker tool's input fields from the event`() {
        install.install(CODEX)

        val stop = parseObject(codexHooks.readText())!!.obj("hooks")!!.list("Stop").toString()

        assertThat(stop).contains(""""type":"mcp_tool","server":"entangler"""")
        assertThat(stop).contains(
            """"input":{"event":"${'$'}{hook_event_name}","session_id":"${'$'}{session_id}","cwd":"${'$'}{cwd}",""" +
                """"stop_hook_active":"${'$'}{stop_hook_active}","turn_id":"${'$'}{turn_id}"}"""
        )
    }

    @Test
    fun `reinstalling keeps one codex server entry and uninstalling deletes the file if empty`() {
        val first = install.install(CODEX)
        val again = install.install(CODEX)

        assertThat(first.lines().take(2)).containsExactly("wrote $codexHooks", "wrote $codexConfig").inOrder()
        assertThat(again).isEqualTo("wrote $codexHooks\nwrote $codexConfig")
        assertThat(occurrences(codexConfig, "[mcp_servers.entangler]")).isEqualTo(1)
        assertThat(codexConfig.readText()).startsWith("# >>> entangler\n")
        assertThat(install.remove()).isEqualTo("cleaned $codexHooks\ncleaned $codexConfig")
        assertThat(codexConfig.exists()).isFalse()
    }

    @Test
    fun `installs Devin command hooks in nested config and preserves other settings on removal`() {
        devinConfig.writeText(EXISTING)

        assertThat(install.install(DEVIN)).contains("no additional setup")
        val written = devinConfig.readText()
        assertThat(written).contains("/other/tool")
        assertThat(written).contains("$LAUNCHED devin")
        assertThat(occurrences(devinConfig, "$LAUNCHED devin")).isEqualTo(5)

        install.remove()
        assertThat(devinConfig.readText()).isEqualTo(EXISTING)
    }

    @Test
    fun `adds a named Antigravity command hook set alongside existing sets and removes only that set`() {
        val theirs = """{
  "linter": {
    "PostToolUse": [
      {
        "matcher": "run_command",
        "hooks": [
          {
            "command": "/other/tool"
          }
        ]
      }
    ]
  }
}
"""
        agyHooks.writeText(theirs)

        assertThat(install.install(AGY)).isEqualTo("wrote $agyHooks\nAntigravity: no additional setup. New sessions pick the hooks up.")
        val written = parseObject(agyHooks.readText())!!
        val ours = written.obj("entangler")!!
        assertThat(written.keys).containsExactly("linter", "entangler")
        assertThat(ours.keys).containsExactly("SessionStart", "PreInvocation", "PreToolUse", "PostToolUse", "Stop")
        assertThat(
            ours.list("SessionStart").toString()
        ).isEqualTo("""[{"type":"command","command":"$LAUNCHED agy","timeout":15}]""")
        assertThat(ours.list("PreToolUse").toString())
            .isEqualTo(
                """[{"matcher":"write_file|edit_file|run_command","hooks":[{"type":"command","command":"$LAUNCHED agy","timeout":30}]}]"""
            )
        assertThat(
            ours.list("PostToolUse").toString()
        ).isEqualTo("""[{"matcher":"*","hooks":[{"type":"command","command":"$LAUNCHED agy","timeout":5}]}]""")
        val once = agyHooks.readText()
        install.refresh()
        assertThat(agyHooks.readText()).isEqualTo(once)

        assertThat(install.remove()).isEqualTo("cleaned $agyHooks")
        assertThat(agyHooks.readText()).isEqualTo(theirs)
    }

    @Test
    fun `removes an Antigravity hooks file created by install and preserves files that are not JSON objects`() {
        install.install(AGY)
        assertThat(agyHooks.exists()).isTrue()
        install.remove()
        assertThat(agyHooks.exists()).isFalse()

        agyHooks.writeText("[]\n")
        assertThat(install.install(AGY)).contains("left $agyHooks alone: it is not a JSON object")
        assertThat(agyHooks.readText()).isEqualTo("[]\n")
    }

    @Test
    fun `install creates the harness directory and writes the complete standalone file`() {
        assertThat(install.install(Extended)).isEqualTo("wrote $extension\nExtended: reload.")

        assertThat(extension.readText()).isEqualTo(EXTENSION)
        assertThat(install.install(Extended)).isEqualTo("wrote $extension")
    }

    @Test
    fun `refresh replaces files marked by entangler even if later lines changed`() {
        install.install(Extended)
        extension.writeText(EXTENSION.lineSequence().first() + "\nexport default 2;\n")

        install.refresh()

        assertThat(extension.readText()).isEqualTo(EXTENSION)
    }

    @Test
    fun `remove deletes files written by entangler`() {
        install.install(Extended)

        assertThat(install.remove()).isEqualTo("cleaned $extension")

        assertThat(extension.exists()).isFalse()
    }

    @Test
    fun `install, refresh and remove leave files written by others at the target path alone`() {
        val theirs = "// mine\nexport default 3;\n"
        extension.parent.createDirectories()
        extension.writeText(theirs)

        assertThat(install.install(Extended)).isEqualTo("left $extension alone: this tool did not write it. Move it away to install")
        assertThat(install.refresh()).isEqualTo("")
        assertThat(install.remove()).isEqualTo("")

        assertThat(extension.readText()).isEqualTo(theirs)
    }

    @Test
    fun `installs pi's extension under its agent directory without embedding the installation path`() {
        assertThat(install.install(PI)).contains("wrote $piExtension")

        assertThat(piExtension.readText()).isEqualTo(PI.setup.content)
        assertThat(piExtension.readText()).doesNotContain(base.toString())
        install.remove()
        assertThat(piExtension.exists()).isFalse()
    }

    @Test
    fun `installs the OpenCode plugin under its config directory without embedding the installation path`() {
        assertThat(install.install(OPENCODE)).contains("wrote $openCodePlugin")

        assertThat(openCodePlugin.readText()).isEqualTo(OPENCODE.setup.content)
        assertThat(openCodePlugin.readText()).doesNotContain(base.toString())
        install.remove()
        assertThat(openCodePlugin.exists()).isFalse()
    }

    @Test
    fun `updates an outdated OpenCode plugin but leaves unrelated plugins alone`() {
        install.install(OPENCODE)
        openCodePlugin.writeText(OPENCODE.setup.content!!.lineSequence().first() + "\nexport default 0;\n")

        install.refresh()

        assertThat(openCodePlugin.readText()).isEqualTo(OPENCODE.setup.content)
        openCodePlugin.writeText("export default 0;\n")
        assertThat(install.install(OPENCODE)).contains("left $openCodePlugin alone: this tool did not write it")
        install.remove()
        assertThat(openCodePlugin.readText()).isEqualTo("export default 0;\n")
    }

    @Test
    fun `install warns and leaves settings unchanged if it would lose comments or a trailing comma`() {
        val commented = "{\n  // mine\n  \"theme\": \"dark\",\n}\n"
        devinConfig.writeText(commented)

        val said = install.install(DEVIN)

        assertThat(said).contains("left $devinConfig alone: it has comments or trailing commas, which writing it again would lose")
        assertThat(devinConfig.readText()).isEqualTo(commented)
    }

    @Test
    fun `launcher gets each hook variable paired with the harness that sets it`() {
        assertThat(given(HARNESSES)).isEqualTo("DEVIN_PROJECT_DIR devin\n")
        assertThat(given(listOf(CLAUDE, CODEX))).isEmpty()
    }

    @Test
    fun `reports a missing harness when its settings directory is absent`() {
        val bare = Install(homeAt(tool), base.resolve("nobody").createDirectories(), HARNESSES)

        assertThat(bare.install(CLAUDE)).contains("found no Claude Code settings directory")
        assertThat(bare.install(CODEX)).contains("found no Codex settings directory")
        assertThat(bare.install(DEVIN)).contains("found no Devin settings directory")
        assertThat(bare.install(OPENCODE)).contains("found no OpenCode settings directory")
        assertThat(bare.install(PI)).contains("found no pi settings directory")
    }

    @Test
    fun `install reports and preserves settings that are not a JSON object`() {
        settings.writeText("[\"not\", \"settings\"]\n")

        val said = install.install(CLAUDE)

        assertThat(said).contains("left $settings alone: it is not a JSON object")
        assertThat(settings.readText()).isEqualTo("[\"not\", \"settings\"]\n")
        assertThat(second.readText()).contains("\"$URL\"")
    }

    @Test
    fun `install and uninstall preserve handlers with an unexpected structure`() {
        settings.writeText(EXISTING.replace("\"type\": \"command\"", "\"type\": [\"command\"]").replace("\"/other/tool\"", "7"))
        val before = settings.readText()

        install.install(CLAUDE)
        val installed = settings.readText()
        install.remove()

        assertThat(before).contains("\"command\": 7")
        assertThat(installed).contains("\"$URL\"")
        assertThat(parseObject(settings.readText())).isEqualTo(parseObject(before))
    }
}
