package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.Finding
import com.toasttab.entangler.engine.UNFORMATTED
import com.toasttab.entangler.session.Told
import com.toasttab.entangler.session.Wording
import org.junit.jupiter.api.Test
import java.nio.file.Path

private fun told(relPath: String, rule: String, line: Int): Told =
    Told(relPath, Path.of("/work/$relPath"), Finding("detekt", rule, "says so", line, 3))

class WordingTest {
    private val wording = Wording(Path.of("/opt/my tools/bin/entangle"))

    @Test
    fun `groups findings by file and counts the rest`() {
        val findings = (1..2).map { told("app/A.kt", "Marked", it) } + told("app/B.kt", "Marked", 1)

        val lines = wording.introduced(findings, 3).lines()

        assertThat(lines.first()).isEqualTo("This repository's static analysis reports problems your changes introduced. Fix them now.")
        assertThat(lines.drop(1)).containsExactly(
            "app/A.kt",
            "  1:3 detekt Marked: says so",
            "  2:3 detekt Marked: says so",
            "app/B.kt",
            "  1:3 detekt Marked: says so",
            "and 3 more",
            "",
        ).inOrder()
        assertThat(wording.introduced(findings, 0)).doesNotContain("more")
    }

    @Test
    fun `turn ends with one line of paths relative to the session, shell-quoted as needed`() {
        val files = listOf("/work/app/A.kt", "/work/app/Two Words.kt", "/else/B.kt").map(Path::of)

        assertThat(wording.remaining(files.take(1), listOf(Path.of("/work")), Path.of("/work"))).isEqualTo(
            "entangler: 1 file has static-analysis findings from this session. Run '/opt/my tools/bin/entangle' check app/A.kt and " +
                "fix what it prints."
        )
        assertThat(wording.remaining(files, listOf(Path.of("/work"), Path.of("/else")), Path.of("/work"))).isEqualTo(
            "entangler: 3 files have static-analysis findings from this session. Run '/opt/my tools/bin/entangle' check app/A.kt " +
                "'app/Two Words.kt' /else/B.kt and fix what it prints."
        )
        assertThat(wording.remaining(files.take(1), listOf(Path.of("/work")), null)).contains(" check /work/app/A.kt and")
    }

    @Test
    fun `for seven files the turn ends with five paths and a command to check their checkout`() {
        val files = (1..7).map { Path.of("/work/app/F$it.kt") }

        assertThat(wording.remaining(files, listOf(Path.of("/work")), Path.of("/work"))).isEqualTo(
            "entangler: 7 files have static-analysis findings from this session (app/F1.kt app/F2.kt app/F3.kt app/F4.kt app/F5.kt " +
                "and 2 more). Run '/opt/my tools/bin/entangle' check . and fix what it prints."
        )
        assertThat(wording.remaining(files, listOf(Path.of("/work")), Path.of("/work/app"))).contains(" check /work and fix")
    }

    @Test
    fun `lists each unformatted file once in the format command and quotes paths the shell would split`() {
        val findings =
            listOf(told("app/Two Words.kt", UNFORMATTED, 1), told("app/Two Words.kt", UNFORMATTED, 2), told("app/It's.kt", UNFORMATTED, 1)) +
                told("app/Plain.kt", UNFORMATTED, 1) + told("app/Marked.kt", "Marked", 1)

        val said = wording.introduced(findings, 0)

        assertThat(said).endsWith(
            "To format: '/opt/my tools/bin/entangle' format '/work/app/Two Words.kt' '/work/app/It'\\''s.kt' /work/app/Plain.kt\n"
        )
    }

    @Test
    fun `lists findings without a command`() {
        assertThat(wording.introduced(listOf(told("app/A.kt", "Marked", 1)), 0)).doesNotContain("To format")
    }

    @Test
    fun `uses singular or plural wording for unnecessary tasks`() {
        assertThat(wording.notNeeded(listOf("detekt"), 1))
            .startsWith("entangler: detekt in that command repeats analyzers that had already checked the 1 source file this branch changes")
        assertThat(wording.notNeeded(listOf("detekt"), 1)).contains("Leave it out of later commands.")
        assertThat(wording.notNeeded(listOf("detekt", "lint"), 4))
            .startsWith("entangler: detekt, lint in that command repeat analyzers that had already checked the 4 source files")
        assertThat(wording.notNeeded(listOf("detekt", "lint"), 4)).contains("Leave them out of later commands.")
    }

    @Test
    fun `includes Gradle task names with their analyzers' findings`() {
        val said = wording.found(listOf("detekt", "lint"), listOf(told("app/A.kt", "Marked", 4)), 0)

        assertThat(said).startsWith("entangler: the analyzers behind detekt, lint report these problems in the source files")
        assertThat(said).endsWith("app/A.kt\n  4:3 detekt Marked: says so\n")
    }

    @Test
    fun `lists tasks covered by analyzers and stays silent if there are none`() {
        assertThat(wording.standing(emptyList(), false)).isNull()
        assertThat(wording.standing(listOf("detekt", "lint"), true)).contains("the Gradle tasks detekt, lint check each source file")
        assertThat(
            wording.standing(listOf("detekt", "lint"), true)
        ).contains(
            "lint here reads Kotlin files, a module's own build scripts and its XML resources, such as layouts, drawables and " +
                "strings.xml. After changing Java, an Android manifest or a resource file that is not XML, such as an image, run its task."
        )
        assertThat(wording.standing(listOf("detekt"), false)).contains("'/opt/my tools/bin/entangle' check <file>...")
        assertThat(wording.standing(listOf("detekt"), false)).doesNotContain("lint")
    }
}
