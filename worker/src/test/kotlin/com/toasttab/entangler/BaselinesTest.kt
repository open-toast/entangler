package com.toasttab.entangler

import com.toasttab.entangler.engine.Baselines
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

private const val DETEKT =
    """<?xml version="1.0" ?>
<SmellBaseline>
  <ManuallySuppressedIssues>
    <ID>LongMethod:Foo.kt:Foo${'$'}fun run(a: Map&lt;String, Int&gt;)</ID>
  </ManuallySuppressedIssues>
  <CurrentIssues>
    <ID>MagicNumber:Bar.kt:Bar${'$'}5</ID>
    <ID>MagicNumber:Foo.kt:Foo${'$'}7</ID>
  </CurrentIssues>
</SmellBaseline>
"""

private const val LINT =
    """<?xml version="1.0" encoding="UTF-8"?>
<issues format="6" by="lint 9.5.1" type="baseline">
    <issue id="SdCardPath" message="one">
        <location file="a/src/main/java/Foo.kt" line="3"/>
    </issue>
    <issue id="NewApi" message="two">
        <location file="b/src/main/java/Bar.kt" line="4"/>
        <location file="a/src/main/java/Foo.kt" line="9"/>
    </issue>
    <issue id="Other" message="three">
        <location file="b/src/main/java/Bar.kt" line="5"/>
    </issue>
</issues>
"""

private val FILES = listOf("Foo.kt", "Bar.kt")

class BaselinesTest {
    private val directory = Files.createTempDirectory("baselines")
    private val baselines = Baselines(directory.resolve("scratch"), Disk())

    @Test
    fun `detekt copies only ids that name the file byte for byte`() {
        val baseline = directory.resolve("detekt.xml").also { it.writeText(DETEKT) }

        val slice = baselines.detekt(baseline, "Foo.kt").readText()

        assertContains(slice, "<ID>LongMethod:Foo.kt:Foo${'$'}fun run(a: Map&lt;String, Int&gt;)</ID>")
        assertContains(slice, "<ID>MagicNumber:Foo.kt:Foo${'$'}7</ID>")
        assertFalse("Bar.kt" in slice)
        assertContains(slice, "<SmellBaseline>")
    }

    @Test
    fun `preserves entry bytes for files with non-ASCII names`() {
        val entry = "<ID>MagicNumber:Café.kt:Café${'$'}naïve(): Int</ID>"
        val baseline = directory.resolve("detekt.xml").also { it.writeText(DETEKT.replace("<ID>MagicNumber:Bar.kt:Bar${'$'}5</ID>", entry)) }

        val slice = baselines.detekt(baseline, "Café.kt").readText()

        assertContains(slice, entry)
        assertFalse("Foo.kt" in slice)
    }

    @Test
    fun `detekt returns an empty baseline for a file with no entries`() {
        val baseline = directory.resolve("detekt.xml").also { it.writeText(DETEKT) }

        assertFalse("<ID>" in baselines.detekt(baseline, "Other.kt").readText())
    }

    @Test
    fun `files with no entries share one slice`() {
        val baseline = directory.resolve("detekt.xml").also { it.writeText(DETEKT) }

        assertEquals(baselines.detekt(baseline, "Other.kt"), baselines.detekt(baseline, "Another.kt"))
        assertNotEquals(baselines.detekt(baseline, "Other.kt"), baselines.detekt(baseline, "Foo.kt"))
    }

    @Test
    fun `lint keeps every issue with a location in the file`() {
        val baseline = directory.resolve("lint.xml").also { it.writeText(LINT) }

        val slice = baselines.lint(baseline, "a/src/main/java/Foo.kt").readText()

        assertContains(slice, "id=\"SdCardPath\"")
        assertContains(slice, "id=\"NewApi\"")
        assertFalse("id=\"Other\"" in slice)
        assertContains(slice, "<issues format=\"6\" by=\"lint 9.5.1\" type=\"baseline\">")
        assertContains(slice, "</issues>")
    }

    @Test
    fun `concurrent requests for the same slices read identical contents`() {
        val baseline = directory.resolve("detekt.xml").also { it.writeText(DETEKT) }
        val alone = Baselines(directory.resolve("alone"), Disk())
        val expected = List(64) { alone.detekt(baseline, FILES[it % 2]).readText() }
        val threads = Executors.newFixedThreadPool(16)

        val slices = threads.invokeAll(List(64) { Callable { baselines.detekt(baseline, FILES[it % 2]).readText() } }).map { it.get() }
        threads.shutdown()

        assertEquals(expected, slices)
    }
}
