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

package com.toasttab.entangler.guidance

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.FAILING_GRADLE
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.corrupt
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.parseObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.readLines
import kotlin.io.path.writeText

internal class GuidanceGradleTest(
    @TempDir temporary: Path
) : GuidanceSetup(temporary) {
    @Test
    fun `reports new branch findings for Gradle tasks covered by the analyzers`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(AFTER)

        val advised = said(hook("PreToolUse", GRADLE))

        assertThat(advised).contains("the analyzers behind detekt report these problems in the source files this branch changes")
        assertThat(advised).contains("$SOURCE\n  3:1 detekt Marked")
        assertThat(advised).doesNotContain("2:1 detekt Marked")
    }

    @Test
    fun `carries excess Gradle task findings over to the next reply`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(TWENTY)

        val first = said(hook("PreToolUse", GRADLE))
        val second = said(hook("PreToolUse", GRADLE))

        assertThat(lines(first)).containsExactlyElementsIn(2..16).inOrder()
        assertThat(first).contains("and 5 more\n")
        assertThat(lines(second)).containsExactlyElementsIn(17..21).inOrder()
    }

    @Test
    fun `says covered Gradle tasks are unnecessary when the analyzers find nothing`() {
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)

        val advised = said(hook("PreToolUse", GRADLE))

        assertThat(advised).contains("detekt in that command repeats analyzers that found no problems in the 1 source file this branch changes")
    }

    @Test
    fun `flags unnecessary Gradle tasks in variables, loops, scripts and background commands`() {
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)
        val scratch = synced.base.resolve("scratch").createDirectories()
        val gate = "G=\"./gradlew --offline\"\nP=:app\n\$G \$P:detekt --continue\n"
        synced.main.resolve("build").createDirectories().resolve("final.sh").writeText(gate)
        synced.main.resolve("x.sh").writeText("#!/bin/sh\n./gradlew detekt\n")
        scratch.resolve("final.sh").writeText("cd ${synced.main}/app\n../gradlew detekt\n")
        val commands =
            listOf(
                "G=\"./gradlew --offline\"; \$G :app:detekt",
                "P=:app; ./gradlew \$P:detekt",
                "G=./gradlew; P=:app; for t in detekt; do \$G \$P:\$t; done",
                "cat > final.sh <<'EOF'\n${gate}EOF\nbash final.sh",
                "./gradlew :app:detekt --continue > gate.log 2>&1 &",
                "bash build/final.sh",
                "sh ./x.sh 2>&1 | tail -40",
                "./x.sh",
                "bash $scratch/final.sh > $scratch/gate.log 2>&1",
            )

        val advised = commands.map { said(hook("PreToolUse", shell(it))) }

        advised.forEach { assertThat(it).contains("detekt in that command repeats analyzers that found no problems in the 1 source file") }
    }

    @Test
    fun `skips advice for apparent Gradle calls that request no tasks and for scripts it cannot read`() {
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)
        val scratch = synced.base.resolve("scratch").createDirectories()
        synced.main.resolve("long.sh").writeText("./gradlew detekt\n" + "# filler\n".repeat(8_000))
        synced.main.resolve("moving.sh").writeText("cd \"\$(dirname \"\$0\")\"\n./gradlew detekt\n")
        scratch.resolve("away.sh").writeText("cd $scratch\n./gradlew detekt\n")
        scratch.resolve("gate").createDirectories()
        val commands =
            listOf(
                "G=git; \$G detekt",
                "\$G :app:detekt",
                "./gradlew test -x detekt -x :detekt-rules:test",
                "git commit -m \"run ./gradlew detekt before pushing\"",
                "grep -rn detekt . | head",
                "bash long.sh",
                "bash moving.sh",
                "bash $scratch/away.sh",
                "bash $scratch/gate",
                "bash missing.sh",
                "./gradlew detekt; echo 'unfinished",
            )

        commands.forEach { assertThat(hook("PreToolUse", shell(it))).isEqualTo(NOTHING) }
    }

    @Test
    fun `answers Gradle tasks if baseline edits affect only files changed on the branch`() {
        synced.main.resolve("config").createDirectories()
        synced.main.resolve("config/baseline.xml").writeText("<ID>Marked:C.kt:x</ID>\n<ID>Marked:Elsewhere.kt:y</ID>\n")
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "baseline")
        synced.report(synced.main, ROOT_PROJECT, BASELINED_PROJECT, emptyMap())
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)

        synced.main.resolve("config/baseline.xml").writeText("<ID>Marked:Elsewhere.kt:y</ID>\n")
        val own = said(hook("PreToolUse", GRADLE))
        synced.main.resolve("config/baseline.xml").writeText("<ID>Marked:C.kt:x</ID>\n")
        val others = hook("PreToolUse", GRADLE)

        assertThat(own).contains("detekt in that command repeats analyzers")
        assertThat(others).isEqualTo(NOTHING)
    }

    @Test
    fun `skips Gradle advice when git can't read the branch base`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(AFTER)
        corrupt(synced.main, BEFORE)

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
    }

    @Test
    fun `skips Gradle task advice and records why when git cannot list files deleted on the branch`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(AFTER)
        deleting = { _, _ -> null }

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, git could not say which files the branch deleted")
    }

    @Test
    fun `skips Gradle task advice if its analyzer missed a file changed on the branch and logs the path`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(BROKEN)

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, detekt could not check $SOURCE")
    }

    @Test
    fun `skips Gradle task advice during a merge and logs why`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(AFTER)
        synced.main.resolve(".git/MERGE_HEAD").writeText("")

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, a merge or rebase is unfinished")
    }

    @Test
    fun `answers lint requests for branches with edited and deleted XML resources but skips image-only changes`() {
        synced.report(synced.main, ROOT_PROJECT, APP_PROJECT.replace(""""tasks": {""", LINTED), emptyMap())
        listOf(LAYOUT, IMAGE).forEach { synced.main.resolve(it).parent.createDirectories() }
        synced.main.resolve(OLD_LAYOUT).writeText(CLEAN_LAYOUT)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "layout")
        sync()
        branchFromHere()
        synced.main.resolve(OLD_LAYOUT).deleteExisting()
        synced.main.resolve(LAYOUT).writeText(CLEAN_LAYOUT)

        val advised = said(hook("PreToolUse", LINT_GRADLE))
        synced.main.resolve(IMAGE).writeText("not XML")
        val withImage = hook("PreToolUse", LINT_GRADLE)

        assertThat(advised).contains("lint in that command repeats analyzers that found no problems in the 1 source file this branch changes")
        assertThat(withImage).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, the branch changes $IMAGE")
    }

    @Test
    fun `after a resource deletion, reports lint findings in the remaining configurations`() {
        synced.report(synced.main, ROOT_PROJECT, APP_PROJECT.replace(""""tasks": {""", LINTED), emptyMap())
        listOf(OLD_LAYOUT, WIDE_LAYOUT).forEach {
            synced.main.resolve(it).also { file -> file.parent.createDirectories() }.writeText(CLEAN_LAYOUT)
        }
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "layouts")
        sync()
        branchFromHere()

        val whole = hook("PreToolUse", LINT_GRADLE)
        synced.main.resolve(OLD_LAYOUT).deleteExisting()
        val advised = said(hook("PreToolUse", LINT_GRADLE))

        assertThat(said(whole)).contains("found no problems")
        assertThat(advised).startsWith("entangler: the analyzers behind lint report these problems")
        assertThat(advised).endsWith("$WIDE_LAYOUT\n  1:1 lint MissingDefaultResource: has no default\n")
    }

    @Test
    fun `skips advice for lint tasks that check dependencies when the branch changes files elsewhere`() {
        val judging = LINTED.replace(""""agp": "9.5.1"""", """"agp": "9.5.1", "dependencies": true""")
        synced.report(synced.main, ROOT_PROJECT, APP_PROJECT.replace(""""tasks": {""", judging), emptyMap())
        sync()
        branchFromHere()
        synced.main.resolve("shared/src").createDirectories().resolve("S.kt").writeText(CLEAN)

        assertThat(hook("PreToolUse", LINT_GRADLE)).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, the lint of :app also judges the projects it depends on, which the branch changes")
    }

    @Test
    fun `skips Gradle task advice after a build script change fails to sync and logs the unsynced build`() {
        sync()
        branchFromHere()
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        synced.main.resolve("app/build.gradle").writeText("// not allowed\n")
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)

        hook("PreToolUse", GRADLE)
        wirings.settle(synced.worktree, "app/src/C.kt", SYNC_LIMIT)
        val after = hook("PreToolUse", GRADLE)

        assertThat(after).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, a build is not synced as the checkout is now")
    }

    @Test
    fun `skips Gradle advice when a file changed on the branch is unreadable`() {
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN + "// filler\n".repeat(120_000))

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
    }

    @Test
    fun `returns the command to wait for sync when asked for Gradle tasks during a build script sync`() {
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)
        synced.main.resolve("app/build.gradle").writeText("// app, changed\n")
        go.deleteExisting()

        val advised = said(hook("PreToolUse", GRADLE))

        assertThat(advised).contains("nothing can be said of what detekt would find")
        assertThat(advised).containsMatch("That took \\d+ s the last time and has run for \\d+ s\\.")
        assertThat(advised).contains("find in the source files this branch changes: ${home.launcher} check app/build.gradle app/src/C.kt\n")
        letSync()
        assertThat(wirings.syncing(synced.worktree, "app/src/C.kt")).isNull()
        assertThat(hook("PreToolUse", GRADLE)).contains("found no problems")
    }

    @Test
    fun `skips Gradle advice when the list of new files is incomplete`() {
        sync()
        branchFromHere()
        val added = synced.main.resolve("added").createDirectories()
        repeat(5_001) { added.resolve("$it.txt").writeText("") }

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
    }

    @Test
    fun `gives no Gradle advice when files have findings the branch didn't introduce`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText("$BEFORE\nclass Added\n")

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
    }
}
