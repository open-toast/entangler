package com.toasttab.entangler

import com.toasttab.entangler.workspace.ProjectWiring
import com.toasttab.entangler.workspace.SpotlessFormat
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val synced: ProjectWiring by lazy { formatted.build.rootProject() }

private fun format(name: String): SpotlessFormat =
    synced.spotless!!.formats.single { it.name == name }

class SyncScriptTest {
    @Test
    fun `reports each Spotless format's steps, inputs, encoding and line endings`() {
        val spotless = synced.spotless!!

        assertEquals(listOf("kotlin", "notes"), spotless.formats.map { it.name })
        assertEquals(
            listOf(listOf("ktlint"), listOf("trimTrailingWhitespace", "endWithNewline")),
            spotless.formats.map { format ->
                format.steps.map { it.name }
            }
        )
        assertEquals(listOf("GIT_ATTRIBUTES_FAST_ALLSAME" to "UTF-8"), spotless.formats.map { it.ending to it.encoding }.distinct())
        assertEquals(listOf(null, null), spotless.formats.map { it.unable })
        assertTrue(format("kotlin").covers("src/main/kotlin/A.kt"))
        assertFalse(format("kotlin").covers("other/src/main/kotlin/B.kt"))
        assertTrue(format("notes").covers("notes/a.txt"))
        assertTrue(spotless.lib.any { it.substringAfterLast('/').startsWith("spotless-lib-") }, spotless.lib.toString())
    }

    @Test
    fun `reads a format after requesting its task triggers Spotless setup`() {
        val lists = formatted.build.otherProject().spotless!!.formats.single()

        assertEquals(listOf("endWithNewline"), lists.steps.map { it.name })
        assertTrue(lists.covers("other/names.list"))
        assertFalse(lists.covers("names.list"))
    }

    @Test
    fun `records step files with checkout files relative to the checkout`() {
        val state = formatted.build.state(format("kotlin").steps.single().state)
        val written = String(Base64.getDecoder().decode(state.str("bytes")), Charsets.ISO_8859_1)

        assertEquals(listOf(".editorconfig", "built/com/example/rules/1.0/rules-1.0.jar"), state.strings("local"))
        assertTrue(state.strings("fetched").all { it.startsWith("$ktlintRepository/") }, state.strings("fetched").toString())
        assertTrue(state.strings("fetched").any { it.endsWith("/ktlint-cli-$KTLINT.jar") }, state.strings("fetched").toString())
        assertFalse(formatted.build.root.toString() in written)
        assertTrue("/@entangler-checkout@/.editorconfig" in written)
    }

    @Test
    fun `ignores jars in configurations named for Spotless because Spotless resolves no step files there`() {
        val state = formatted.build.state(format("kotlin").steps.single().state)

        assertFalse((state.strings("local") + state.strings("fetched")).any { "hooked" in it }, state.toString())
    }

    @Test
    fun `marks formats with unresolved steps as unread and fails offline sync`() {
        val build = FormattedBuild("com.example:missing:1.0")

        build.sync().build()
        val unread = build.rootProject()
        val formats = unread.spotless!!.formats
        val offline = build.sync("--offline").buildAndFail()

        assertNotNull(formats.single { it.name == "kotlin" }.unable)
        assertNull(formats.single { it.name == "notes" }.unable)
        assertEquals(setOf("spotless"), unread.tasks["spotlessNotesCheck"])
        assertFalse("spotlessKotlinCheck" in unread.tasks)
        assertTrue("spotlessCheck" in unread.umbrellas, unread.umbrellas.toString())
        assertTrue("com.example:missing:1.0" in offline.output, offline.output)
    }

    @Test
    fun `distinguishes the detekt task run by check from tasks registered for each source set`() {
        val detekt = synced.detekt!!

        assertEquals(listOf("detekt"), detekt.plain.map { it.name })
        assertEquals(emptyList(), detekt.typed.map { it.name })
        assertEquals(setOf("detekt-tr"), synced.tasks["detektMain"])
    }

    @Test
    fun `distinguishes analyzer-only tasks from tasks that do other work`() {
        assertEquals(setOf("detekt"), synced.tasks["detekt"])
        assertEquals(setOf("spotless"), synced.tasks["spotlessCheck"])
        assertEquals(setOf("detekt", "spotless"), synced.tasks["analyze"])
        assertFalse("check" in synced.tasks)
        assertTrue(setOf("check", "build", "everything").all { it in synced.umbrellas }, synced.umbrellas.toString())
    }
}
