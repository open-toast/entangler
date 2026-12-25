package com.toasttab.entangler.cli

import com.toasttab.entangler.Home
import com.toasttab.entangler.Journal
import com.toasttab.entangler.Mode
import com.toasttab.entangler.Settings
import com.toasttab.entangler.Stats
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktrees
import java.nio.file.Path
import java.time.Duration
import kotlin.system.exitProcess

internal class Commands(
    private val home: Home,
    private val settings: Settings,
    private val stats: Stats,
    private val events: Journal,
    private val worktrees: Worktrees,
    private val wirings: Wirings,
    private val status: Status,
    private val check: Check,
    private val format: Format,
) {
    fun run(words: List<String>): String =
        when (words.firstOrNull()) {
            "status" -> status.render()

            "ping" -> "${ProcessHandle.current().pid()}\n"

            "report" -> Report.render(events.file)

            "stats" -> {
                stats.flush()
                stats.report(words.getOrNull(1)?.toLongOrNull()?.let(Duration::ofHours) ?: STATS_WINDOW)
            }

            "check" -> words.drop(1).joinToString("") { check.print(Path.of(it)) }

            "format" -> words.drop(1).joinToString("") { format.rewrite(Path.of(it)) }

            "mode" -> mode(words.getOrNull(1))

            "sync" -> words.getOrNull(1)?.let { sync(Path.of(it)) } ?: "usage: sync <path in the repository>\n"

            "install" -> install(words.drop(1))

            "reinstall" -> said(listOf(Install(home, home.httpPort(), USER_HOME).refresh()))

            "uninstall" -> said(listOf(Install(home, home.httpPort(), USER_HOME).remove()))

            "stop" -> {
                Thread.ofVirtual().start {
                    Thread.sleep(STOP_DELAY)
                    exitProcess(0)
                }
                "stopping\n"
            }

            else -> "commands: status report stats check format sync mode install reinstall uninstall stop\n"
        }

    private fun mode(requested: String?): String {
        val mode = if (requested == null) settings.mode() else settings.mode(requested)
        return if (mode == null) "expected one of ${Mode.entries.joinToString(" ") { it.name.lowercase() }}\n" else "${mode.name.lowercase()}\n"
    }

    private fun sync(path: Path): String {
        val worktree = worktrees.at(path) ?: return outside(path)
        return wirings.sync(worktree)
    }

    private fun install(words: List<String>): String {
        val install = Install(home, home.httpPort(), USER_HOME)
        install.link()?.let { return "$it\n" }
        val written =
            words.ifEmpty { HARNESSES }.map { harness ->
                when (harness) {
                    "claude" -> install.claude()
                    "codex" -> install.codex()
                    else -> "unknown harness $harness"
                }
            }
        return said(written + STARTS)
    }

    private fun said(results: List<String>): String =
        results.flatMap { it.lines() }.filter(String::isNotEmpty).distinct().joinToString("") { "$it\n" }
}

internal fun outside(path: Path): String =
    "$path: not in a git checkout with a Gradle wrapper\n"

private val HARNESSES = listOf("claude", "codex")
private val USER_HOME: Path = Path.of(System.getProperty("user.home"))
private const val STARTS =
    "entangler now works in every git checkout with a Gradle wrapper at its root. The first time a session changes a file in a " +
        "checkout, its Gradle builds are synced in the background, which takes a minute or two."
private val STATS_WINDOW = Duration.ofHours(24)
private val STOP_DELAY = Duration.ofMillis(100)
