package com.toasttab.entangler.bridge.spotless

import com.diffplug.spotless.FormatterStep
import com.diffplug.spotless.Lint
import com.diffplug.spotless.generic.EndWithNewlineStep
import com.diffplug.spotless.generic.ReplaceRegexStep
import com.diffplug.spotless.generic.TrimTrailingWhitespaceStep
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.bridge.Reply
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.ObjectOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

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

private class Reading : FormatterStep {
    override fun getName(): String =
        "reading"

    override fun format(rawUnix: String, file: File): String =
        file.readText()

    override fun close() {
    }
}

private class Naming : FormatterStep {
    override fun getName(): String =
        "naming"

    override fun format(rawUnix: String, file: File): String =
        "${file.path}\n$rawUnix"

    override fun close() {
    }
}

private fun step(made: FormatterStep, local: Map<String, String> = emptyMap(), file: String? = null): Map<String, Any?> {
    val bytes = ByteArrayOutputStream()
    ObjectOutputStream(bytes).use { it.writeObject(made) }
    return mapOf("name" to made.name, "id" to made.name, "bytes" to bytes.toByteArray(), "local" to local, "file" to file)
}

private fun ask(content: String, steps: List<Map<String, Any?>>, root: Path = Path.of("/checkout"), ending: String = "\n"): Reply =
    SpotlessBridge().apply(
        mapOf("content" to content, "path" to "$root/src/A.kt", "root" to root.toString(), "ending" to ending, "steps" to steps)
    )

private fun Reply.list(key: String): List<*> =
    this[key] as List<*>

class SpotlessBridgeTest {
    @Test
    fun `runs each step on the previous step's output and lists the steps that changed it`() {
        val reply = ask("one  \ntwo", listOf(step(TrimTrailingWhitespaceStep.create()), step(EndWithNewlineStep.create())))

        assertThat(reply["content"]).isEqualTo("one\ntwo\n")
        assertThat(reply.list("changed")).containsExactly("trimTrailingWhitespace", "endWithNewline").inOrder()
        assertThat(reply.list("lints")).isEmpty()
        assertThat(reply.list("failed")).isEmpty()
    }

    @Test
    fun `returns the original content when no step changes it`() {
        val reply = ask("one\n", listOf(step(TrimTrailingWhitespaceStep.create()), step(EndWithNewlineStep.create())))

        assertThat(reply["content"]).isEqualTo("one\n")
        assertThat(reply.list("changed")).isEmpty()
    }

    @Test
    fun `returns content with the format's line endings`() {
        val reply = ask("one\r\ntwo  \r\n", listOf(step(TrimTrailingWhitespaceStep.create())), ending = "\r\n")

        assertThat(reply["content"]).isEqualTo("one\r\ntwo\r\n")
        assertThat(ask("one\r\ntwo\r\n", listOf(step(TrimTrailingWhitespaceStep.create())))["content"]).isEqualTo("one\ntwo\n")
    }

    @Test
    fun `reports the line and code for a lint issue a step leaves unfixed`() {
        val reply = ask("fine\nTODO later\n", listOf(step(ReplaceRegexStep.lint("no-todo", "TODO", "finish it"))))

        assertThat(reply.list("lints")).containsExactly(listOf("no-todo", "2", "TODO", "finish it"))
        assertThat(reply["content"]).isEqualTo("fine\nTODO later\n")
    }

    @Test
    fun `reports a thrown lint issue at its line after later steps run`() {
        val root = Files.createTempDirectory("bridge").toRealPath()
        root.resolve("header.txt").writeText("// header\n")
        val heading = step(Heading(File("$MARK/header.txt")))

        val alone = ask("fine\nflagged\n", listOf(step(Flagging())), root)
        val moved = ask("fine\nflagged\n", listOf(step(Flagging()), heading), root)

        assertThat(alone.list("lints")).containsExactly(listOf("flagging", "2", "no-flag", "flagged here"))
        assertThat(moved.list("lints")).containsExactly(listOf("flagging", "3", "no-flag", "flagged here"))
        assertThat(moved["content"]).isEqualTo("// header\nfine\nflagged\n")
    }

    @Test
    fun `reports a step failure for any other exception`() {
        val reply = ask("fine\n", listOf(step(Throwing()), step(EndWithNewlineStep.create())))

        assertThat(reply.list("failed")).containsExactly(listOf("throwing", "java.lang.IllegalStateException: not source yet"))
        assertThat(reply.list("lints")).isEmpty()
    }

    @Test
    fun `reads marked files from the checkout unless the request specifies another location`() {
        val root = Files.createTempDirectory("bridge").toRealPath()
        root.resolve("header.txt").writeText("// in the checkout\n")
        val elsewhere = Files.createTempFile("header", ".txt").also { it.writeText("// elsewhere\n") }
        val heading = Heading(File("$MARK/header.txt"))

        val redirected = ask("fine\n", listOf(step(heading, mapOf("header.txt" to elsewhere.toString()))), root)

        assertThat(ask("fine\n", listOf(step(heading)), root)["content"]).isEqualTo("// in the checkout\nfine\n")
        assertThat(redirected["content"]).isEqualTo("// elsewhere\nfine\n")
    }

    @Test
    fun `returns only the failure when a step cannot be read`() {
        val unread = mapOf("name" to "ktlint", "id" to "ktlint", "bytes" to ByteArray(4), "local" to emptyMap<String, String>())

        val reply = ask("fine\n", listOf(unread))

        assertThat(reply.keys).containsExactly("unable")
        assertThat((reply["unable"] as String)).startsWith("ktlint: ")
    }

    @Test
    fun `passes a step its own file and gives the other steps the original path`() {
        val copy = Files.createTempFile("copy", ".txt")
        copy.writeText("what the copy holds\n")

        val reply = ask("the content\n", listOf(step(Reading(), file = copy.toString()), step(Naming())))

        assertThat(reply["content"]).isEqualTo("/checkout/src/A.kt\nwhat the copy holds\n")
        assertThat(reply.list("changed")).containsExactly("reading", "naming").inOrder()
    }
}
