package com.toasttab.entangler.evals

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import kotlin.io.path.readText

private val ROW = json("""{"count": 2, "cost": 0.5, "name": "n", "digits": "7", "flag": true, "none": null, "list": ["a", 1, "b"]}""")

class RowsTest {
    @Test
    fun `accepts only numeric values as numbers`() {
        assertThat(ROW.number("count")).isEqualTo(2.0)
        assertThat(ROW.number("cost")).isEqualTo(0.5)
        assertThat(listOf("digits", "flag", "none", "list", "absent").mapNotNull { ROW.number(it) }).isEmpty()
    }

    @Test
    fun `extracts only strings from an array`() {
        assertThat(ROW.texts("list")).containsExactly("a", "b").inOrder()
        assertThat(ROW.texts("absent")).isEmpty()
    }

    @Test
    fun `names the missing key when a required string is absent`() {
        assertThat(ROW.need("name")).isEqualTo("n")
        assertThat(assertThrows<IllegalStateException> { ROW.need("absent") }).hasMessageThat().contains("\"absent\"")
    }

    @Test
    fun `writes one row per line and skips non-object lines when reading rows back`() {
        val file = temporary().resolve("results.jsonl")

        assertThat(records(file)).isEmpty()
        record(file, json("""{"run": "a"}"""))
        Files.writeString(file, file.readText() + "not json\n")
        record(file, json("""{"run": "b"}"""))

        assertThat(records(file).map { it.need("run") }).containsExactly("a", "b").inOrder()
    }

    @Test
    fun `counts sessions with turns unless the row says otherwise`() {
        val rows =
            listOf("""{"run": "a", "turns": 3}""", """{"run": "b", "turns": 3, "ran": true}""", """{"run": "c", "turns": 0}""")
                .plus(listOf("""{"run": "d", "turns": 3, "ran": false}""", """{"run": "e", "turns": 3, "ran": null}""", """{"run": "f"}"""))
                .map { json(it) }

        assertThat(ran(rows).map { it.need("run") }).containsExactly("a", "b").inOrder()
    }

    @Test
    fun `sums known session costs`() {
        assertThat(
            spent(listOf(json("""{"cost_usd": 1.5}"""), json("""{"cost_usd": null}"""), json("{}"), json("""{"cost_usd": 2}""")))
        ).isEqualTo(3.5)
    }

    @Test
    fun `expands a leading tilde to the home directory`() {
        assertThat(expand("~/.claude", "/home/dev")).isEqualTo("/home/dev/.claude")
        assertThat(expand("~", "/home/dev")).isEqualTo("/home/dev")
        assertThat(expand("/opt/~/x", "/home/dev")).isEqualTo("/opt/~/x")
        assertThat(expand("~other/x", "/home/dev")).isEqualTo("~other/x")
    }

    @Test
    fun `resolves symlinks in the existing part of a path`() {
        val directory = temporary()
        val link = Files.createSymbolicLink(directory.resolve("link"), Files.createDirectory(directory.resolve("real")))

        assertThat(real(link.resolve("not/there/../yet"))).isEqualTo(directory.resolve("real/not/yet"))
        assertThat(real(link)).isEqualTo(directory.resolve("real"))
    }

    @Test
    fun `reports refusals on stderr and exits with status 1`() {
        val refusal = refusal("no")

        assertThat(refusal.message).isEqualTo("no")
        assertThat(refusal.statusCode).isEqualTo(1)
        assertThat(refusal.printError).isTrue()
    }
}
