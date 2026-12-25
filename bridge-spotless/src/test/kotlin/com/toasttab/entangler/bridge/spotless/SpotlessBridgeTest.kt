package com.toasttab.entangler.bridge.spotless

import com.diffplug.spotless.FormatterStep
import com.diffplug.spotless.Lint
import com.diffplug.spotless.generic.EndWithNewlineStep
import com.diffplug.spotless.generic.ReplaceRegexStep
import com.diffplug.spotless.generic.TrimTrailingWhitespaceStep
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.ObjectOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val MARK = "/@entangler-checkout@"

private class Flagging : FormatterStep {
    override fun getName(): String =
        "flagging"

    override fun format(rawUnix: String, file: File): String? {
        val line = rawUnix.lines().indexOfFirst { it == "flagged" }
        if (line >= 0) {
            throw Lint.atLine(line + 1, "no-flag", "flagged\nhere").shortcut()
        }
        return null
    }

    override fun close() {
    }
}

private class Throwing : FormatterStep {
    override fun getName(): String =
        "throwing"

    override fun format(rawUnix: String, file: File): String =
        error("not source yet")

    override fun close() {
    }
}

private class Heading(
    private val read: File
) : FormatterStep {
    override fun getName(): String =
        "heading"

    override fun format(rawUnix: String, file: File): String =
        read.readText() + rawUnix

    override fun close() {
    }
}

private fun step(made: FormatterStep, local: Map<String, String> = emptyMap()): Map<String, Any?> {
    val bytes = ByteArrayOutputStream()
    ObjectOutputStream(bytes).use { it.writeObject(made) }
    return mapOf("name" to made.name, "id" to made.name, "bytes" to bytes.toByteArray(), "local" to local)
}

private fun ask(content: String, steps: List<Map<String, Any?>>, root: Path = Path.of("/checkout"), ending: String = "\n"): Map<String, Any?> =
    SpotlessBridge().apply(
        mapOf("content" to content, "path" to "$root/src/A.kt", "root" to root.toString(), "ending" to ending, "steps" to steps)
    )

class SpotlessBridgeTest {
    @Test
    fun `runs each step on the previous step's output and lists the steps that changed it`() {
        val reply = ask("one  \ntwo", listOf(step(TrimTrailingWhitespaceStep.create()), step(EndWithNewlineStep.create())))

        assertEquals("one\ntwo\n", reply["content"])
        assertEquals(listOf("trimTrailingWhitespace", "endWithNewline"), reply["changed"])
        assertEquals(emptyList<Any>(), reply["lints"])
        assertEquals(emptyList<Any>(), reply["failed"])
    }

    @Test
    fun `returns the original content when no step changes it`() {
        val reply = ask("one\n", listOf(step(TrimTrailingWhitespaceStep.create()), step(EndWithNewlineStep.create())))

        assertEquals("one\n", reply["content"])
        assertEquals(emptyList<Any>(), reply["changed"])
    }

    @Test
    fun `returns content with the format's line endings`() {
        val reply = ask("one\r\ntwo  \r\n", listOf(step(TrimTrailingWhitespaceStep.create())), ending = "\r\n")

        assertEquals("one\r\ntwo\r\n", reply["content"])
        assertEquals("one\ntwo\n", ask("one\r\ntwo\r\n", listOf(step(TrimTrailingWhitespaceStep.create())))["content"])
    }

    @Test
    fun `reports the line and code for a lint issue a step leaves unfixed`() {
        val reply = ask("fine\nTODO later\n", listOf(step(ReplaceRegexStep.lint("no-todo", "TODO", "finish it"))))

        assertEquals(listOf(listOf("no-todo", "2", "TODO", "finish it")), reply["lints"])
        assertEquals("fine\nTODO later\n", reply["content"])
    }

    @Test
    fun `reports a thrown lint issue at its line after later steps run`() {
        val root = Files.createTempDirectory("bridge").toRealPath()
        root.resolve("header.txt").writeText("// header\n")
        val heading = step(Heading(File("$MARK/header.txt")))

        val alone = ask("fine\nflagged\n", listOf(step(Flagging())), root)
        val moved = ask("fine\nflagged\n", listOf(step(Flagging()), heading), root)

        assertEquals(listOf(listOf("flagging", "2", "no-flag", "flagged here")), alone["lints"])
        assertEquals(listOf(listOf("flagging", "3", "no-flag", "flagged here")), moved["lints"])
        assertEquals("// header\nfine\nflagged\n", moved["content"])
    }

    @Test
    fun `reports a step failure for any other exception`() {
        val reply = ask("fine\n", listOf(step(Throwing()), step(EndWithNewlineStep.create())))

        assertEquals(listOf(listOf("throwing", "java.lang.IllegalStateException: not source yet")), reply["failed"])
        assertEquals(emptyList<Any>(), reply["lints"])
    }

    @Test
    fun `reads marked files from the checkout unless the request specifies another location`() {
        val root = Files.createTempDirectory("bridge").toRealPath()
        root.resolve("header.txt").writeText("// in the checkout\n")
        val elsewhere = Files.createTempFile("header", ".txt").also { it.writeText("// elsewhere\n") }
        val heading = Heading(File("$MARK/header.txt"))

        assertEquals("// in the checkout\nfine\n", ask("fine\n", listOf(step(heading)), root)["content"])
        assertEquals("// elsewhere\nfine\n", ask("fine\n", listOf(step(heading, mapOf("header.txt" to elsewhere.toString()))), root)["content"])
    }

    @Test
    fun `returns only the failure when a step cannot be read`() {
        val unread = mapOf("name" to "ktlint", "id" to "ktlint", "bytes" to ByteArray(4), "local" to emptyMap<String, String>())

        val reply = ask("fine\n", listOf(unread))

        assertEquals(setOf("unable"), reply.keys)
        assertTrue((reply["unable"] as String).startsWith("ktlint: "), reply.toString())
    }
}
