package com.toasttab.entangler.evals

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private fun help(vararg words: String): String {
    val home = temporary()
    return evals(FakeMachine(home.toString()), places(home)).test(words.toList() + "--help").stdout
}

class MainTest {
    @Test
    fun `lists run and report for the to-do app and a project command group`() {
        val commands = help().substringAfter("Commands:").lines().mapNotNull { Regex("^  (\\w+) ").find(it)?.groupValues?.get(1) }

        assertThat(commands).containsExactly("run", "report", "project").inOrder()
    }

    @Test
    fun `lists all project subcommands in help`() {
        val commands = help("project").substringAfter("Commands:").lines().mapNotNull { Regex("^  (\\w+) ").find(it)?.groupValues?.get(1) }

        assertThat(commands).containsExactly("run", "report", "homes", "steps", "stop", "watch").inOrder()
    }

    @Test
    fun `shows a description and options for every command`() {
        assertThat(help("run")).contains("--session-cap")
        assertThat(help("report")).contains("[<results>]")
        assertThat(help("project", "run")).contains("--grade-pending")
        assertThat(help("project", "report")).contains("--project")
        assertThat(help("project", "homes")).contains("--from")
        assertThat(help("project", "steps")).contains("--first")
        assertThat(help("project", "stop")).contains("--project")
        assertThat(help("project", "watch")).contains("--brief")
    }

    @Test
    fun `resolves entangler paths from the home and checkout`() {
        val home = temporary()
        val places = places(home)

        assertThat(places.installed.launcher).isEqualTo(home.resolve(".entangler/bin/entangle"))
        assertThat(places.tasks).isEqualTo(home.resolve("checkout/evals/tasks.json"))
        assertThat(places.rates).isEqualTo(home.resolve("checkout/evals/rates.json"))
        assertThat(places.acceptance).isEqualTo(home.resolve("checkout/evals/acceptance"))
        assertThat(places.template).isEqualTo(home.resolve("checkout/evals/var/template"))
        assertThat(places.runs).isEqualTo(home.resolve("checkout/evals/var/runs"))
        assertThat(places.results).isEqualTo(home.resolve("checkout/evals/var/results.jsonl"))
    }
}
