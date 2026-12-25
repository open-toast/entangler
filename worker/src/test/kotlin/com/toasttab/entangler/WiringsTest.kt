package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.Tool
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val FETCHED_LIB = "/cache/modules-2/files-2.1/com.diffplug.spotless/spotless-lib/4.12.0/0a1b/spotless-lib-4.12.0.jar"
private const val APP = """{"path": ":app", "dir": "app", "script": "app/build.gradle"}"""
private const val STATE = """{"bytes": "AAEC", "local": [], "fetched": ["$FETCHED_LIB"]}"""
private const val FORMATTED_ROOT =
    """{"path": ":", "dir": "", "script": "build.gradle", "spotless": {"lib": ["$FETCHED_LIB"], "formats": [
  {"name": "kotlin", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "", "includes": ["src/**/*.kt"]}], "steps": [{"name": "ktlint", "state": "held"}]}
]}}"""

private const val BUF_ROOT =
    """{"path": ":", "dir": "", "script": "build.gradle", "buf": {"dir": "", "modules": [],
  "exe": "/cache/modules-2/files-2.1/build.buf/buf/1.71.0/0a1b/buf-1.71.0-osx-aarch_64.exe"}}"""

class WiringsTest {
    @Test
    fun `sync saves project reports for the worktree to use`() {
        val synced = SyncedRepository()
        val wirings = synced.wirings()

        val result = wirings.sync(synced.worktree)

        assertThat(result).startsWith(".: 2 projects in ")
        assertThat(synced.agp(synced.wirings())).isEqualTo("9.5.1")
        assertThat(synced.models().size).isEqualTo(1)
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `nothing counts as synced until the first sync finishes`() {
        val synced = SyncedRepository()
        Files.delete(synced.main.resolve("gradlew"))

        assertThat(synced.agp(synced.wirings())).isNull()
        assertThat(synced.wirings().sync(synced.worktree)).isEqualTo("${synced.main} has no Gradle wrapper and settings script to sync\n")
    }

    @Test
    fun `a checkout with identical build logic reuses the model without syncing`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        val linked = synced.base.resolve("linked")
        synced.git("worktree", "add", "--quiet", "--detach", linked.toString())

        assertThat(synced.agp(synced.wirings(), Worktree(linked, Repo(synced.main)))).isEqualTo("9.5.1")
        assertThat(synced.runs(linked)).isEqualTo(0)
    }

    @Test
    fun `uses the last model after build logic changes until a relevant file triggers a sync`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        synced.main.resolve("build.gradle").writeText("// root, changed\n")
        synced.report(synced.main, "9.6.0")
        val wirings = synced.wirings()

        assertThat(synced.agp(wirings)).isEqualTo("9.5.1")
        assertThat(wirings.of(synced.worktree).unsynced).containsExactly("")
        Thread.sleep(300)
        assertThat(synced.runs(synced.main)).isEqualTo(1)

        wirings.need(synced.worktree, "app/src/main/kotlin/A.kt")
        synced.await(2)

        assertThat(synced.agp(synced.wirings())).isEqualTo("9.6.0")
        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `uses a stale model until the next sync when the sync script or logic changes`() {
        for (part in listOf(Home::syncScript, Home::syncLogic)) {
            val synced = SyncedRepository()
            val file = part(synced.home)
            file.parent.createDirectories()
            file.writeText("reports one thing")
            synced.wirings().sync(synced.worktree)
            assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

            file.writeText("reports another")
            val wirings = synced.wirings()

            assertThat(synced.agp(wirings)).isEqualTo("9.5.1")
            assertThat(wirings.of(synced.worktree).unsynced).containsExactly("")
        }
    }

    @Test
    fun `inspecting an unsynced checkout skips sync until a relevant file needs it`() {
        val synced = SyncedRepository()
        val wirings = synced.wirings()

        assertThat(synced.agp(wirings)).isNull()
        assertThat(wirings.describe(synced.worktree)).containsExactly(".: not synced")
        Thread.sleep(300)
        assertThat(synced.runs(synced.main)).isEqualTo(0)

        wirings.need(synced.worktree, "app/src/main/kotlin/A.kt")
        synced.await(1)

        assertThat(synced.agp(synced.wirings())).isEqualTo("9.5.1")
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `selects the synced model matching the worktree's script from two versions`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        synced.main.resolve("app/build.gradle").writeText("// app, changed\n")
        synced.report(synced.main, "9.6.0")
        synced.wirings().sync(synced.worktree)

        assertThat(synced.agp(synced.wirings())).isEqualTo("9.6.0")
        synced.main.resolve("app/build.gradle").writeText("// app\n")
        assertThat(synced.agp(synced.wirings())).isEqualTo("9.5.1")
        assertThat(synced.models().size).isEqualTo(1)
    }

    @Test
    fun `tracks catalog changes to a version pinned at sync without syncing again`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        synced.main.resolve("gradle/libs.versions.toml").writeText(SYNCED_CATALOG.replace("2.0.0", "2.1.0"))
        val wirings = synced.wirings()

        assertThat(wirings.of(synced.worktree).version(Tool.DETEKT, "2.0.0")).isEqualTo("2.1.0")
        assertThat(wirings.describe(synced.worktree).single()).matches("""\.: 2 projects, synced \S+""")
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `sync stores only Spotless steps referenced by a project`() {
        val synced = SyncedRepository()
        synced.report(synced.main, FORMATTED_ROOT, APP, mapOf("held" to STATE, "unnamed" to STATE))

        synced.wirings().sync(synced.worktree)
        val wiring = synced.wirings().of(synced.worktree)

        assertThat(wiring.state("held")!!.fetched).containsExactly(FETCHED_LIB)
        assertThat(wiring.state("unnamed")).isNull()
    }

    @Test
    fun `changing a catalog version used by Spotless requires a new sync`() {
        val synced = SyncedRepository()
        synced.report(synced.main, FORMATTED_ROOT, APP, mapOf("held" to STATE))
        synced.wirings().sync(synced.worktree)
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

        synced.main.resolve("gradle/libs.versions.toml").writeText(SYNCED_CATALOG.replace("2.0.0", "2.1.0"))
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

        synced.main.resolve("gradle/libs.versions.toml").writeText(SYNCED_CATALOG.replace("4.12.0", "4.13.0"))
        val wirings = synced.wirings()

        assertThat(wirings.of(synced.worktree).unsynced).containsExactly("")
        assertThat(wirings.of(synced.worktree).state("held")).isNotNull()
    }

    @Test
    fun `changing the buf executable version in the catalog requires a new sync`() {
        val synced = SyncedRepository()
        val catalog =
            SYNCED_CATALOG.replace("[libraries]", "buf = \"1.71.0\"\n\n[libraries]") +
                "buf = { module = \"build.buf:buf\", version.ref = \"buf\" }\n"
        synced.main.resolve("gradle/libs.versions.toml").writeText(catalog)
        synced.report(synced.main, BUF_ROOT, APP, emptyMap())
        synced.wirings().sync(synced.worktree)
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

        synced.main.resolve("gradle/libs.versions.toml").writeText(catalog.replace("1.71.0", "1.76.0"))

        assertThat(synced.wirings().of(synced.worktree).unsynced).containsExactly("")
    }

    @Test
    fun `skips nested builds with their own wrapper`() {
        val synced = SyncedRepository()
        val nested = synced.main.resolve("other").createDirectories()
        nested.resolve("settings.gradle").writeText("")
        nested.resolve("gradlew").writeText(GRADLE_STAND_IN)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "nested")

        assertThat(synced.wirings().describe(synced.worktree).map { it.substringBefore(':') }).containsExactly(".")
    }
}
