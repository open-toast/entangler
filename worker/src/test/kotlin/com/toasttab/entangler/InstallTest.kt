package com.toasttab.entangler

import com.toasttab.entangler.cli.Install
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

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
        assertContains(written, "/other/tool")
        assertContains(written, "Bash(ls)")
        assertContains(written, "http://127.0.0.1:47912/hook/claude/token")
        assertContains(written, "bin/entangle hook claude")
        assertContains(written, "Edit|Write|MultiEdit|Bash")
    }

    @Test
    fun `installing twice does not duplicate handlers`() {
        install.claude(root)
        install.claude(root)

        assertEquals(3, Regex("/hook/claude/token").findAll(settings.readText()).count())
        assertEquals(2, Regex("bin/entangle hook claude").findAll(settings.readText()).count())
    }

    @Test
    fun `replaces hooks installed under the launcher's old name`() {
        install.claude(root)
        settings.writeText(settings.readText().replace("bin/entangle hook", "bin/entangler hook"))

        install.claude(root)

        assertFalse("bin/entangler hook" in settings.readText())
        assertEquals(2, Regex("bin/entangle hook claude").findAll(settings.readText()).count())
    }

    @Test
    fun `uninstall restores the original settings`() {
        settings.parent.createDirectories()
        settings.writeText(EXISTING)
        install.claude(root)

        install.remove(root, listOf(root))

        assertEquals(parseObject(EXISTING), parseObject(settings.readText()))
    }

    @Test
    fun `refresh rewrites only installed harnesses`() {
        install.claude(root)
        settings.writeText(settings.readText().replace("47912", "1"))

        install.refresh(root, listOf(root))

        assertContains(settings.readText(), "http://127.0.0.1:47912/hook/claude/token")
        assertFalse(root.resolve(".codex").exists())
    }

    @Test
    fun `refresh leaves a checkout without handlers unchanged`() {
        settings.parent.createDirectories()
        settings.writeText(EXISTING)

        assertEquals("", install.refresh(root, listOf(root)))

        assertEquals(EXISTING, settings.readText())
    }

    @Test
    fun `claude install says no action is needed for new hooks and stays silent for unchanged hooks`() {
        assertContains(install.claude(root), "no further setup")
        assertFalse("no further setup" in install.claude(root))
    }

    @Test
    fun `codex install prompts for trust only when hooks are new or changed`() {
        val hooks = root.resolve(".codex/hooks.json")

        assertContains(install.codex(root, listOf(root)), "trust these hooks")
        assertFalse("trust these hooks" in install.codex(root, listOf(root)))
        hooks.writeText(hooks.readText().replace("bin/entangle hook", "bin/entangler hook"))
        assertContains(install.codex(root, listOf(root)), "trust these hooks")
    }

    @Test
    fun `codex gets hooks in the main checkout and a server entry in each worktree`() {
        val worktree = root.resolve("worktree")
        worktree.resolve(".codex").createDirectories()
        worktree.resolve(".codex/config.toml").writeText("model = \"x\"\n")

        install.codex(root, listOf(root, worktree))

        assertContains(root.resolve(".codex/hooks.json").readText(), "\"mcp_tool\"")
        assertContains(root.resolve(".codex/hooks.json").readText(), "bin/entangle hook codex")
        assertContains(worktree.resolve(".codex/config.toml").readText(), "[mcp_servers.entangler]")
        install.remove(root, listOf(root, worktree))
        assertEquals("model = \"x\"\n", worktree.resolve(".codex/config.toml").readText())
        assertFalse("mcp_tool" in root.resolve(".codex/hooks.json").readText())
    }
}
