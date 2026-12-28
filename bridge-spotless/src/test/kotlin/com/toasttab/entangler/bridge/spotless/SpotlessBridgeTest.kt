package com.toasttab.entangler.bridge.spotless

import com.diffplug.spotless.FormatterStep
import com.diffplug.spotless.Lint
import com.diffplug.spotless.generic.EndWithNewlineStep
import com.diffplug.spotless.generic.ReplaceRegexStep
import com.diffplug.spotless.generic.TrimTrailingWhitespaceStep
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.bridge.protocol.SpotlessFailure
import com.toasttab.entangler.bridge.protocol.SpotlessFormatted
import com.toasttab.entangler.bridge.protocol.SpotlessLint
import com.toasttab.entangler.bridge.protocol.SpotlessReply
import com.toasttab.entangler.bridge.protocol.SpotlessRequest
import com.toasttab.entangler.bridge.protocol.SpotlessUnreadable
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

private class Unreporting : FormatterStep {
    override fun getName(): String =
        "unreporting"

    override fun format(rawUnix: String, file: File): String? =
        null

    override fun lint(content: String, file: File): List<Lint> =
        error("cannot check")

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

private class Remembering(
    private val read: File
) : FormatterStep {
    private var held: String? = null

    override fun getName(): String =
        "remembering"

    override fun format(rawUnix: String, file: File): String =
        (held ?: read.readText().also { held = it }) + rawUnix

    override fun close() {
    }
}

private fun step(made: FormatterStep, local: Map<String, String> = emptyMap(), file: String? = null): SpotlessRequest.Step {
    val bytes = ByteArrayOutputStream()
    ObjectOutputStream(bytes).use { it.writeObject(made) }
    return SpotlessRequest.Step(made.name, made.name, bytes.toByteArray(), local, file)
}

private fun reply(content: String, steps: List<SpotlessRequest.Step>, root: Path, ending: String): SpotlessReply =
    SpotlessBridge().format(SpotlessRequest(content, "$root/src/A.kt", root.toString(), ending, steps, emptyMap()))

private fun ask(
    content: String,
    steps: List<SpotlessRequest.Step>,
    root: Path = Path.of("/checkout"),
    ending: String = "\n"
): SpotlessFormatted =
    reply(content, steps, root, ending) as SpotlessFormatted

class SpotlessBridgeTest {
    @Test
    fun `runs each step on the previous step's output and lists the steps that changed it`() {
        val reply = ask("one  \ntwo", listOf(step(TrimTrailingWhitespaceStep.create()), step(EndWithNewlineStep.create())))

        assertThat(reply.content).isEqualTo("one\ntwo\n")
        assertThat(reply.changed).containsExactly("trimTrailingWhitespace", "endWithNewline").inOrder()
        assertThat(reply.lints).isEmpty()
        assertThat(reply.failed).isEmpty()
    }

    @Test
    fun `returns the original content when no step changes it`() {
        val reply = ask("one\n", listOf(step(TrimTrailingWhitespaceStep.create()), step(EndWithNewlineStep.create())))

        assertThat(reply.content).isEqualTo("one\n")
        assertThat(reply.changed).isEmpty()
    }

    @Test
    fun `returns content with the format's line endings`() {
        val reply = ask("one\r\ntwo  \r\n", listOf(step(TrimTrailingWhitespaceStep.create())), ending = "\r\n")

        assertThat(reply.content).isEqualTo("one\r\ntwo\r\n")
        assertThat(ask("one\r\ntwo\r\n", listOf(step(TrimTrailingWhitespaceStep.create()))).content).isEqualTo("one\ntwo\n")
    }

    @Test
    fun `reports the line and code for a lint issue a step leaves unfixed`() {
        val reply = ask("fine\nTODO later\n", listOf(step(ReplaceRegexStep.lint("no-todo", "TODO", "finish it"))))

        assertThat(reply.lints).containsExactly(SpotlessLint(2, "TODO", "finish it"))
        assertThat(reply.content).isEqualTo("fine\nTODO later\n")
    }

    @Test
    fun `reports a thrown lint issue at its line after later steps run`() {
        val root = Files.createTempDirectory("bridge").toRealPath()
        root.resolve("header.txt").writeText("// header\n")
        val heading = step(Heading(File("$MARK/header.txt")))

        val alone = ask("fine\nflagged\n", listOf(step(Flagging())), root)
        val moved = ask("fine\nflagged\n", listOf(step(Flagging()), heading), root)

        assertThat(alone.lints).containsExactly(SpotlessLint(2, "no-flag", "flagged here"))
        assertThat(moved.lints).containsExactly(SpotlessLint(3, "no-flag", "flagged here"))
        assertThat(moved.content).isEqualTo("// header\nfine\nflagged\n")
    }

    @Test
    fun `reports a step failure for any other exception`() {
        val reply = ask("fine\n", listOf(step(Throwing()), step(EndWithNewlineStep.create())))

        assertThat(reply.failed).containsExactly(SpotlessFailure("throwing", "java.lang.IllegalStateException: not source yet"))
        assertThat(reply.lints).isEmpty()
    }

    @Test
    fun `reports a step failure when the step can't report its findings`() {
        val reply = ask("fine\n", listOf(step(Unreporting())))

        assertThat(reply.failed).containsExactly(SpotlessFailure("unreporting", "java.lang.IllegalStateException: cannot check"))
        assertThat(reply.lints).isEmpty()
    }

    @Test
    fun `reads marked files from the checkout unless the request specifies another location`() {
        val root = Files.createTempDirectory("bridge").toRealPath()
        root.resolve("header.txt").writeText("// in the checkout\n")
        val elsewhere = Files.createTempFile("header", ".txt").also { it.writeText("// elsewhere\n") }
        val heading = Heading(File("$MARK/header.txt"))

        val redirected = ask("fine\n", listOf(step(heading, mapOf("header.txt" to elsewhere.toString()))), root)

        assertThat(ask("fine\n", listOf(step(heading)), root).content).isEqualTo("// in the checkout\nfine\n")
        assertThat(redirected.content).isEqualTo("// elsewhere\nfine\n")
    }

    @Test
    fun `reuses a step until a settings file changes content, then reloads it`() {
        val root = Files.createTempDirectory("bridge").toRealPath()
        val header = root.resolve("header.txt")
        val steps = listOf(step(Remembering(File("$MARK/header.txt"))))
        val bridge = SpotlessBridge()

        fun ask(holds: String): String =
            (
                bridge.format(
                    SpotlessRequest("fine\n", "$root/src/A.kt", root.toString(), "\n", steps, mapOf("$root/settings" to holds))
                ) as SpotlessFormatted
                )
                .content

        header.writeText("// one\n")
        val first = ask("one")
        header.writeText("// two\n")
        val kept = ask("one")
        val again = ask("two")

        assertThat(first).isEqualTo("// one\nfine\n")
        assertThat(kept).isEqualTo("// one\nfine\n")
        assertThat(again).isEqualTo("// two\nfine\n")
    }

    @Test
    fun `returns only the failure when a step cannot be read`() {
        val unread = SpotlessRequest.Step("ktlint", "ktlint", ByteArray(4), emptyMap(), null)

        val reply = reply("fine\n", listOf(unread), Path.of("/checkout"), "\n")

        assertThat((reply as SpotlessUnreadable).reason).startsWith("ktlint: ")
    }

    @Test
    fun `passes a step its own file and gives the other steps the original path`() {
        val copy = Files.createTempFile("copy", ".txt")
        copy.writeText("what the copy holds\n")

        val reply = ask("the content\n", listOf(step(Reading(), file = copy.toString()), step(Naming())))

        assertThat(reply.content).isEqualTo("/checkout/src/A.kt\nwhat the copy holds\n")
        assertThat(reply.changed).containsExactly("reading", "naming").inOrder()
    }
}
