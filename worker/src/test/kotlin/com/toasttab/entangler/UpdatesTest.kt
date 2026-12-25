package com.toasttab.entangler

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private val INSTALLED = "a".repeat(40)
private val NEWER = "b".repeat(40)
private val NEWEST = "c".repeat(40)
private const val HOUR = 3_600_000L

private class Repository(
    var main: String?
) {
    var lookups = 0
    var now = 10 * HOUR
    val cache: Path = Files.createTempDirectory("updates").resolve("var/update.json")

    fun updates(stamp: String?): Updates =
        Updates(stamp, cache, { now }) {
            lookups++
            main
        }
}

class UpdatesTest {
    @Test
    fun `stays silent when main matches the installed commit`() {
        val updates = Repository(INSTALLED).updates(INSTALLED)

        updates.refresh()

        assertNull(updates.difference())
    }

    @Test
    fun `reports both commits when main differs from the installed commit`() {
        val updates = Repository(NEWER).updates("$INSTALLED\n")

        updates.refresh()

        assertEquals("entangler on main (bbbbbbb) differs from this installation (aaaaaaa)", updates.difference())
    }

    @Test
    fun `checks main again after an hour`() {
        val repository = Repository(NEWER)
        val updates = repository.updates(INSTALLED)
        updates.refresh()
        repository.now += HOUR - 1
        updates.refresh()
        assertEquals(1, repository.lookups)

        repository.main = NEWEST
        repository.now += 1
        updates.refresh()

        assertEquals(2, repository.lookups)
        assertEquals("entangler on main (ccccccc) differs from this installation (aaaaaaa)", updates.difference())
    }

    @Test
    fun `failed lookups keep the last result and retry in an hour`() {
        val repository = Repository(NEWER)
        val updates = repository.updates(INSTALLED)
        updates.refresh()
        repository.main = null
        repository.now += HOUR

        updates.refresh()
        updates.refresh()

        assertEquals(2, repository.lookups)
        assertEquals("entangler on main (bbbbbbb) differs from this installation (aaaaaaa)", updates.difference())
    }

    @Test
    fun `workers on the same build reuse the saved lookup result`() {
        val repository = Repository(NEWER)
        repository.updates(INSTALLED).refresh()

        val restarted = repository.updates(INSTALLED)
        restarted.refresh()

        assertEquals(1, repository.lookups)
        assertEquals("entangler on main (bbbbbbb) differs from this installation (aaaaaaa)", restarted.difference())
    }

    @Test
    fun `a new build drops the old result and checks main right away`() {
        val repository = Repository(NEWER)
        repository.updates(INSTALLED).refresh()
        repository.main = null

        val upgraded = repository.updates(NEWER)
        assertNull(upgraded.difference())
        upgraded.refresh()

        assertEquals(2, repository.lookups)
        assertNull(upgraded.difference())
    }

    @Test
    fun `skips the lookup for a build without a commit`() {
        val repository = Repository(NEWER)

        for (stamp in listOf(null, "", "HEAD")) {
            val updates = repository.updates(stamp)
            updates.refresh()
            assertNull(updates.difference())
        }

        assertEquals(0, repository.lookups)
    }

    @Test
    fun `ignores lookup results that aren't commits`() {
        val updates = Repository("fatal: could not read from remote repository").updates(INSTALLED)

        updates.refresh()

        assertNull(updates.difference())
    }

    @Test
    fun `notifies each session once and again when main changes`() {
        val repository = Repository(NEWER)
        val updates = repository.updates(INSTALLED)
        updates.refresh()

        assertEquals(updates.difference(), updates.tell("one"))
        assertNull(updates.tell("one"))
        assertEquals(updates.difference(), updates.tell("two"))

        repository.main = NEWEST
        repository.now += HOUR
        updates.refresh()

        assertEquals("entangler on main (ccccccc) differs from this installation (aaaaaaa)", updates.tell("one"))
    }
}
