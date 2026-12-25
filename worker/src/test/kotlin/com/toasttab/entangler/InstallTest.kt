package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.cli.Install
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val EXISTING =
    """{"permissions":{"allow":["Bash(ls)"]},"hooks":{"PostToolUse":[{"matcher":"Write","hooks":[{"type":"command","command":"/other/tool"}]}]}}"""

class InstallTest {
    private val root = Files.createTempDirectory("install")
    private val install = Install(Home(root.resolve("tool")), 47912, "token")
    private val settings = root.resolve(".claude/settings.local.json")

    @Test
    fun `install preserves other settings and hooks`() {
        settings.parent.createDirectories()
        settings.writeText(EXISTING)

        install.claude(root)

        val written = settings.readText()
        assertThat(written).contains("/other/tool")
        assertThat(written).contains("Bash(ls)")
        assertThat(written).contains("http://127.0.0.1:47912/hook/claude/token")
        assertThat(written).contains("bin/entangle hook claude")
        assertThat(written).contains("Edit|Write|MultiEdit|Bash")
    }

    @Test
    fun `installing twice does not duplicate handlers`() {
        install.claude(root)
        install.claude(root)

        assertThat(Regex("/hook/claude/token").findAll(settings.readText()).count()).isEqualTo(3)
        assertThat(Regex("bin/entangle hook claude").findAll(settings.readText()).count()).isEqualTo(2)
    }

    @Test
    fun `replaces hooks installed under the launcher's old name`() {
        install.claude(root)
        settings.writeText(settings.readText().replace("bin/entangle hook", "bin/entangler hook"))

        install.claude(root)

        assertThat(settings.readText()).doesNotContain("bin/entangler hook")
        assertThat(Regex("bin/entangle hook claude").findAll(settings.readText()).count()).isEqualTo(2)
    }

    @Test
    fun `uninstall restores the original settings`() {
        settings.parent.createDirectories()
        settings.writeText(EXISTING)
        install.claude(root)

        install.remove(root, listOf(root))

        assertThat(parseObject(settings.readText())).isEqualTo(parseObject(EXISTING))
    }

    @Test
    fun `refresh rewrites only installed harnesses`() {
        install.claude(root)
        settings.writeText(settings.readText().replace("47912", "1"))

        install.refresh(root, listOf(root))

        assertThat(settings.readText()).contains("http://127.0.0.1:47912/hook/claude/token")
        assertThat(root.resolve(".codex").exists()).isFalse()
    }

    @Test
    fun `refresh leaves a checkout without handlers unchanged`() {
        settings.parent.createDirectories()
        settings.writeText(EXISTING)

        assertThat(install.refresh(root, listOf(root))).isEqualTo("")

        assertThat(settings.readText()).isEqualTo(EXISTING)
    }

    @Test
    fun `claude install says no action is needed for new hooks and stays silent for unchanged hooks`() {
        assertThat(install.claude(root)).contains("no further setup")
        assertThat(install.claude(root)).doesNotContain("no further setup")
    }

    @Test
    fun `codex install prompts for trust only when hooks are new or changed`() {
        val hooks = root.resolve(".codex/hooks.json")

        assertThat(install.codex(root, listOf(root))).contains("trust these hooks")
        assertThat(install.codex(root, listOf(root))).doesNotContain("trust these hooks")
        hooks.writeText(hooks.readText().replace("bin/entangle hook", "bin/entangler hook"))
        assertThat(install.codex(root, listOf(root))).contains("trust these hooks")
    }

    @Test
    fun `codex gets hooks in the main checkout and a server entry in each worktree`() {
        val worktree = root.resolve("worktree")
        worktree.resolve(".codex").createDirectories()
        worktree.resolve(".codex/config.toml").writeText("model = \"x\"\n")

        install.codex(root, listOf(root, worktree))

        assertThat(root.resolve(".codex/hooks.json").readText()).contains("\"mcp_tool\"")
        assertThat(root.resolve(".codex/hooks.json").readText()).contains("bin/entangle hook codex")
        assertThat(worktree.resolve(".codex/config.toml").readText()).contains("[mcp_servers.entangler]")
        install.remove(root, listOf(root, worktree))
        assertThat(worktree.resolve(".codex/config.toml").readText()).isEqualTo("model = \"x\"\n")
        assertThat(root.resolve(".codex/hooks.json").readText()).doesNotContain("mcp_tool")
    }
}
