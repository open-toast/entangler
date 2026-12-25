package com.toasttab.entangler

import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.Tool
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WiringsTest {
    @Test
    fun `sync saves project reports for the worktree to use`() {
        val synced = SyncedRepository()
        val wirings = synced.wirings()

        val result = wirings.sync(synced.worktree)

        assertTrue(result.startsWith(".: 2 projects in "), result)
        assertEquals("9.5.1", synced.agp(synced.wirings()))
        assertEquals(1, synced.models().size)
        assertEquals(1, synced.runs(synced.main))
    }

    @Test
    fun `nothing counts as synced until the first sync finishes`() {
        val synced = SyncedRepository()
        Files.delete(synced.main.resolve("gradlew"))

        assertNull(synced.agp(synced.wirings()))
        assertEquals("${synced.main} has no Gradle wrapper and settings script to sync\n", synced.wirings().sync(synced.worktree))
    }

    @Test
    fun `a checkout with identical build logic reuses the model without syncing`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        val linked = synced.base.resolve("linked")
        synced.git("worktree", "add", "--quiet", "--detach", linked.toString())

        assertEquals("9.5.1", synced.agp(synced.wirings(), Worktree(linked, Repo(synced.main))))
        assertEquals(0, synced.runs(linked))
    }

    @Test
    fun `uses the last model after build logic changes until a relevant file triggers a sync`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        synced.main.resolve("build.gradle").writeText("// root, changed\n")
        synced.report(synced.main, "9.6.0")
        val wirings = synced.wirings()

        assertEquals("9.5.1", synced.agp(wirings))
        assertEquals(listOf(""), wirings.of(synced.worktree).unsynced)
        Thread.sleep(300)
        assertEquals(1, synced.runs(synced.main))

        wirings.need(synced.worktree, "app/src/main/kotlin/A.kt")
        synced.await(2)

        assertEquals("9.6.0", synced.agp(synced.wirings()))
        assertEquals(2, synced.runs(synced.main))
    }

    @Test
    fun `serves a stale model from another sync script version until the next sync`() {
        val synced = SyncedRepository()
        synced.home.syncScript.parent.createDirectories()
        synced.home.syncScript.writeText("// reports one thing\n")
        synced.wirings().sync(synced.worktree)
        assertEquals(emptyList(), synced.wirings().of(synced.worktree).unsynced)

        synced.home.syncScript.writeText("// reports another\n")
        val wirings = synced.wirings()

        assertEquals("9.5.1", synced.agp(wirings))
        assertEquals(listOf(""), wirings.of(synced.worktree).unsynced)
    }

    @Test
    fun `inspecting an unsynced checkout skips sync until a relevant file needs it`() {
        val synced = SyncedRepository()
        val wirings = synced.wirings()

        assertNull(synced.agp(wirings))
        assertEquals(listOf(".: not synced"), wirings.describe(synced.worktree))
        Thread.sleep(300)
        assertEquals(0, synced.runs(synced.main))

        wirings.need(synced.worktree, "app/src/main/kotlin/A.kt")
        synced.await(1)

        assertEquals("9.5.1", synced.agp(synced.wirings()))
        assertEquals(1, synced.runs(synced.main))
    }

    @Test
    fun `selects the synced model matching the worktree's script from two versions`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        synced.main.resolve("app/build.gradle").writeText("// app, changed\n")
        synced.report(synced.main, "9.6.0")
        synced.wirings().sync(synced.worktree)

        assertEquals("9.6.0", synced.agp(synced.wirings()))
        synced.main.resolve("app/build.gradle").writeText("// app\n")
        assertEquals("9.5.1", synced.agp(synced.wirings()))
        assertEquals(1, synced.models().size)
    }

    @Test
    fun `tracks catalog changes to a version pinned at sync without syncing again`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        synced.main.resolve("gradle/libs.versions.toml").writeText(SYNCED_CATALOG.replace("1.8.0", "1.9.0"))
        val wirings = synced.wirings()

        assertEquals("1.9.0", wirings.of(synced.worktree).version(Tool.KTLINT, "1.8.0"))
        assertTrue(
            wirings.describe(synced.worktree).single().matches(Regex("""\.: 2 projects, synced \S+""")),
            wirings.describe(synced.worktree).single()
        )
        assertEquals(1, synced.runs(synced.main))
    }

    @Test
    fun `skips nested builds with their own wrapper`() {
        val synced = SyncedRepository()
        val nested = synced.main.resolve("other").createDirectories()
        nested.resolve("settings.gradle").writeText("")
        nested.resolve("gradlew").writeText(GRADLE_STAND_IN)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "nested")

        assertEquals(listOf("."), synced.wirings().describe(synced.worktree).map { it.substringBefore(':') })
    }
}
