package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.cli.Install
import org.junit.jupiter.api.Test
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

class InstallTest {
    private val base: Path = Files.createTempDirectory("install").toRealPath()
    private val user = base.resolve("user")
    private val tool = base.resolve("tool").createDirectories()
    private val install = Install(Home(tool), 47912, user)
    private val settings = user.resolve(".claude/settings.json")
    private val direct = user.resolve(".claude-second/settings.json")
    private val codexHooks = user.resolve(".codex/hooks.json")
    private val codexConfig = user.resolve(".codex/config.toml")
    private val link = user.resolve(".entangler")

    init {
        listOf(".claude", ".claude-second", ".claude2", ".codex").forEach { user.resolve(it).createDirectories() }
    }

    private fun occurrences(file: Path, text: String): Int =
        Regex(Regex.escape(text)).findAll(file.readText()).count()

    @Test
    fun `adds hooks to every claude installation and preserves existing settings`() {
        settings.writeText(EXISTING)

        install.claude()

        val written = settings.readText()
        assertThat(written).contains("/other/tool")
        assertThat(written).contains("Bash(ls)")
        assertThat(written).contains("\"$URL\"")
        assertThat(written).contains("$LAUNCHED claude")
        assertThat(written).contains("Edit|Write|MultiEdit|Bash")
        assertThat(direct.readText()).contains("\"$URL\"")
        assertThat(user.resolve(".claude2/settings.json").exists()).isFalse()
    }

    @Test
    fun `writes settings without a token or installation path`() {
        install.claude()
        install.codex()

        listOf(settings, codexHooks, codexConfig).forEach { assertThat(it.readText()).doesNotContain(base.toString()) }
        assertThat(occurrences(settings, "/hook/claude\"")).isEqualTo(3)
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
        assertThat(Install(Home(link), 47912, user).link()).isNull()
    }

    @Test
    fun `installing twice does not duplicate handlers`() {
        install.claude()
        install.claude()

        assertThat(occurrences(settings, URL)).isEqualTo(3)
        assertThat(occurrences(settings, "$LAUNCHED claude")).isEqualTo(2)
    }

    @Test
    fun `replaces legacy hooks that use a token, launcher path or old launcher name`() {
        install.claude()
        settings.writeText(
            settings.readText().replace("$URL\"", "$URL/0123abcd\"").replaceFirst(LAUNCHED, "/somewhere/entangler/bin/entangle hook")
                .replace(LAUNCHED, "/somewhere/entangler/bin/entangler hook")
        )

        install.claude()

        assertThat(settings.readText()).doesNotContain("/somewhere/")
        assertThat(settings.readText()).doesNotContain("0123abcd")
        assertThat(occurrences(settings, "$LAUNCHED claude")).isEqualTo(2)
        assertThat(occurrences(settings, "$URL\"")).isEqualTo(3)
    }

    @Test
    fun `uninstall restores settings byte for byte and removes the link`() {
        settings.writeText(EXISTING)
        install.link()
        install.claude()
        install.codex()

        install.remove()

        assertThat(settings.readText()).isEqualTo(EXISTING)
        assertThat(Files.isSymbolicLink(link)).isFalse()
    }

    @Test
    fun `uninstall preserves links to other installations`() {
        Files.createSymbolicLink(link, base.resolve("elsewhere"))

        install.remove()

        assertThat(Files.isSymbolicLink(link)).isTrue()
    }

    @Test
    fun `refresh rewrites only installed harnesses`() {
        install.claude()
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
        assertThat(install.claude()).contains("no further setup")
        assertThat(install.claude()).doesNotContain("no further setup")
    }

    @Test
    fun `codex install prompts for trust only when hooks are new or changed`() {
        assertThat(install.codex()).contains("trust these hooks")
        assertThat(install.codex()).doesNotContain("trust these hooks")
        codexHooks.writeText(codexHooks.readText().replace(LAUNCHED, "/somewhere/bin/entangle hook"))
        assertThat(install.codex()).contains("trust these hooks")
    }

    @Test
    fun `installs and removes hooks and a server entry in the codex home directory`() {
        codexConfig.writeText("model = \"x\"\n")

        install.codex()

        assertThat(codexHooks.readText()).contains("\"mcp_tool\"")
        assertThat(codexHooks.readText()).contains("$LAUNCHED codex")
        assertThat(codexConfig.readText()).contains("[mcp_servers.entangler]")
        assertThat(codexConfig.readText()).contains("exec ~/.entangler/bin/entangle-mcp")
        install.remove()
        assertThat(codexConfig.readText()).isEqualTo("model = \"x\"\n")
        assertThat(codexHooks.exists()).isFalse()
    }

    @Test
    fun `reports a missing harness when its settings directory is absent`() {
        val bare = Install(Home(tool), 47912, base.resolve("nobody").createDirectories())

        assertThat(bare.claude()).contains("found no Claude Code settings directory")
        assertThat(bare.codex()).contains("found no Codex settings directory")
    }

    @Test
    fun `migrates per-repository installs to all sessions`() {
        val repo = base.resolve("repo")
        val worktree = base.resolve("worktree")
        repo.resolve(".git/worktrees/one").createDirectories()
        repo.resolve(".git/worktrees/one/gitdir").writeText("$worktree/.git\n")
        listOf(repo.resolve(".claude"), repo.resolve(".codex"), worktree.resolve(".codex"), tool.resolve("var/run")).forEach {
            it.createDirectories()
        }
        val local = repo.resolve(".claude/settings.local.json")
        local.writeText(
            """{"permissions":{"allow":["Bash(ls)"]},"hooks":{"Stop":[{"hooks":[{"type":"http","url":"$URL/0123abcd"}]}]}}"""
        )
        repo.resolve(".codex/hooks.json").writeText(
            """{"hooks":{"Stop":[{"hooks":[{"type":"mcp_tool","server":"entangler","tool":"static_analysis"}]}]}}"""
        )
        val server = "# >>> entangler\n[mcp_servers.entangler]\ncommand = \"$tool/bin/entangle-mcp\"\n# <<< entangler\n"
        listOf(repo, worktree).forEach { it.resolve(".codex/config.toml").writeText(server) }
        tool.resolve("var/repos.json").writeText("""[{"root":"$repo"}]""")
        tool.resolve("var/run/token").writeText("0123abcd")

        install.migrate()

        assertThat(parseObject(local.readText())).isEqualTo(parseObject("""{"permissions":{"allow":["Bash(ls)"]}}"""))
        assertThat(repo.resolve(".codex").exists()).isFalse()
        assertThat(worktree.resolve(".codex").exists()).isFalse()
        assertThat(tool.resolve("var/repos.json").exists()).isFalse()
        assertThat(tool.resolve("var/run/token").exists()).isFalse()
        assertThat(settings.readText()).contains("\"$URL\"")
        assertThat(codexHooks.readText()).contains("$LAUNCHED codex")
        assertThat(Files.readSymbolicLink(link)).isEqualTo(tool)
    }

    @Test
    fun `migrates only harnesses installed for the repository`() {
        val repo = base.resolve("repo")
        repo.resolve(".claude").createDirectories()
        repo.resolve(".claude/settings.local.json").writeText("""{"hooks":{"Stop":[{"hooks":[{"type":"http","url":"$URL/0123abcd"}]}]}}""")
        tool.resolve("var").createDirectories()
        tool.resolve("var/repos.json").writeText("""[{"root":"$repo"}]""")

        install.migrate()

        assertThat(repo.resolve(".claude").exists()).isFalse()
        assertThat(settings.readText()).contains("\"$URL\"")
        assertThat(codexHooks.exists()).isFalse()
    }

    @Test
    fun `skips migration when there was no per-repository install`() {
        assertThat(install.migrate()).isEqualTo("")

        assertThat(settings.exists()).isFalse()
        assertThat(link.exists()).isFalse()
    }
}
