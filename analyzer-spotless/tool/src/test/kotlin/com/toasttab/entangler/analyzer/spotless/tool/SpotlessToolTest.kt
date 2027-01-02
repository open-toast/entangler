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

package com.toasttab.entangler.analyzer.spotless.tool

import com.diffplug.spotless.FormatterStep
import com.diffplug.spotless.Lint
import com.diffplug.spotless.generic.EndWithNewlineStep
import com.diffplug.spotless.generic.ReplaceRegexStep
import com.diffplug.spotless.generic.TrimTrailingWhitespaceStep
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.spotless.settings.FAILED
import com.toasttab.entangler.analyzer.spotless.settings.SpotlessSettings
import com.toasttab.entangler.analyzer.spotless.settings.UNCORRECTED
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.ObjectOutputStream
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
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

    override fun close() =
        Unit
}

private class Unflagging : FormatterStep {
    override fun getName(): String =
        "unflagging"

    override fun format(rawUnix: String, file: File): String =
        rawUnix.replace("flagged", "fine")

    override fun close() =
        Unit
}

private class Throwing : FormatterStep {
    override fun getName(): String =
        "throwing"

    override fun format(rawUnix: String, file: File): String =
        error("not source yet")

    override fun close() =
        Unit
}

private class Unreporting : FormatterStep {
    override fun getName(): String =
        "unreporting"

    override fun format(rawUnix: String, file: File): String? =
        null

    override fun lint(content: String, file: File): List<Lint> =
        error("cannot check")

    override fun close() =
        Unit
}

private class Heading(
    private val read: File
) : FormatterStep {
    override fun getName(): String =
        "heading"

    override fun format(rawUnix: String, file: File): String =
        read.readText() + rawUnix

    override fun close() =
        Unit
}

private class Reading : FormatterStep {
    override fun getName(): String =
        "reading"

    override fun format(rawUnix: String, file: File): String =
        file.readText()

    override fun close() =
        Unit
}

private class Naming : FormatterStep {
    override fun getName(): String =
        "naming"

    override fun format(rawUnix: String, file: File): String =
        "${file.path}\n$rawUnix"

    override fun close() =
        Unit
}

private class Remembering(
    private val read: File
) : FormatterStep {
    private var held: String? = null

    override fun getName(): String =
        "remembering"

    override fun format(rawUnix: String, file: File): String =
        (held ?: read.readText().also { held = it }) + rawUnix

    override fun close() =
        Unit
}

private val closed = ConcurrentHashMap.newKeySet<String>()

private class Closing(
    private val named: String,
    private val fails: Boolean
) : FormatterStep {
    override fun getName(): String =
        named

    override fun format(rawUnix: String, file: File): String? =
        null

    override fun close() {
        closed += named
        if (fails) {
            throw IOException("cannot close")
        }
    }
}

private class Outdated : FormatterStep {
    override fun getName(): String =
        "outdated"

    override fun format(rawUnix: String, file: File): String =
        rawUnix.trimEnd() + "\n"

    override fun lint(content: String, file: File): List<Lint> =
        throw NoSuchMethodError("FormatterStep.lint")

    override fun close() =
        Unit
}

private class Unlinked :
    RuntimeException("reports in a way that does not link"),
    Lint.Has {
    override fun getLints(): List<Lint> =
        throw NoSuchMethodError("Lint.Has.getLints")
}

private class Misreporting : FormatterStep {
    override fun getName(): String =
        "misreporting"

    override fun format(rawUnix: String, file: File): String =
        throw Unlinked()

    override fun close() =
        Unit
}

private class Typed : FormatterStep {
    private val type: Class<*> = Int::class.java

    override fun getName(): String =
        "typed"

    override fun format(rawUnix: String, file: File): String =
        "${type.name} $rawUnix"

    override fun close() =
        Unit
}

private class Exhausting : FormatterStep {
    override fun getName(): String =
        "exhausting"

    override fun format(rawUnix: String, file: File): String =
        throw OutOfMemoryError("no memory left")

    override fun close() =
        Unit
}

private const val FILE = "/checkout/src/A.kt"

private fun step(
    made: FormatterStep,
    local: Map<String, String> = emptyMap(),
    file: String? = null,
    unreported: List<String> = emptyList()
): SpotlessSettings.Step {
    val bytes = ByteArrayOutputStream()
    ObjectOutputStream(bytes).use { it.writeObject(made) }
    return SpotlessSettings.Step(made.name, made.name, bytes.toByteArray(), local, file, unreported)
}

private fun request(content: String, steps: List<SpotlessSettings.Step>, root: Path, ending: String, configs: Map<String, String> = emptyMap()) =
    ToolRequest("$root/src/A.kt", content, root.toString(), "", 0, SpotlessSettings(ending, steps, configs))

private fun ask(content: String, steps: List<SpotlessSettings.Step>, root: Path = Path.of("/checkout"), ending: String = "\n"): ToolReply =
    SpotlessTool().analyze(request(content, steps, root, ending))

private val ToolReply.lints: List<ToolFinding>
    get() = findings.filter { it.severity == UNCORRECTED }

private val ToolReply.failed: List<ToolFinding>
    get() = findings.filter { it.severity == FAILED }

class SpotlessToolTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `runs each step on the previous step's output and lists the steps that changed it`() {
        val reply = ask("one  \ntwo", listOf(step(TrimTrailingWhitespaceStep.create()), step(EndWithNewlineStep.create())))

        assertThat(reply.rewrite!!.content).isEqualTo("one\ntwo\n")
        assertThat(reply.rewrite!!.by).containsExactly("trimTrailingWhitespace", "endWithNewline").inOrder()
        assertThat(reply.lints).isEmpty()
        assertThat(reply.failed).isEmpty()
    }

    @Test
    fun `returns the original content when no step changes it`() {
        val reply = ask("one\n", listOf(step(TrimTrailingWhitespaceStep.create()), step(EndWithNewlineStep.create())))

        assertThat(reply.rewrite!!.content).isEqualTo("one\n")
        assertThat(reply.rewrite!!.by).isEmpty()
    }

    @Test
    fun `returns content with the format's line endings`() {
        val reply = ask("one\r\ntwo  \r\n", listOf(step(TrimTrailingWhitespaceStep.create())), ending = "\r\n")

        assertThat(reply.rewrite!!.content).isEqualTo("one\r\ntwo\r\n")
        assertThat(ask("one\r\ntwo\r\n", listOf(step(TrimTrailingWhitespaceStep.create()))).rewrite!!.content).isEqualTo("one\ntwo\n")
    }

    @Test
    fun `omits findings suppressed by code or by entire step`() {
        val lint = ReplaceRegexStep.lint("no-todo", "TODO", "finish it")

        val coded = ask("TODO later\n", listOf(step(lint, unreported = listOf("TODO"))))
        val whole = ask("TODO later\n", listOf(step(lint, unreported = listOf("*"))))
        val other = ask("TODO later\n", listOf(step(lint, unreported = listOf("FIXME"))))

        assertThat(coded.lints).isEmpty()
        assertThat(whole.lints).isEmpty()
        assertThat(other.lints).hasSize(1)
    }

    @Test
    fun `omits step failures when the build suppresses the step or its Spotless error code`() {
        val whole = ask("text\n", listOf(step(Throwing(), unreported = listOf("*"))))
        val coded = ask("text\n", listOf(step(Throwing(), unreported = listOf("java.lang.IllegalStateException"))))
        val other = ask("text\n", listOf(step(Throwing(), unreported = listOf("no-todo"))))

        assertThat(whole.failed).isEmpty()
        assertThat(whole.rewrite!!.content).isEqualTo("text\n")
        assertThat(coded.failed).isEmpty()
        assertThat(other.failed).hasSize(1)
    }

    @Test
    fun `reports the line and code for a lint issue a step leaves unfixed`() {
        val reply = ask("fine\nTODO later\n", listOf(step(ReplaceRegexStep.lint("no-todo", "TODO", "finish it"))))

        assertThat(reply.lints).containsExactly(ToolFinding("TODO", "finish it", FILE, 2, 0, UNCORRECTED))
        assertThat(reply.rewrite!!.content).isEqualTo("fine\nTODO later\n")
    }

    @Test
    fun `reports a thrown lint issue at its line after later steps run`() {
        val root = temporary.resolve("tool").createDirectories().toRealPath()
        root.resolve("header.txt").writeText("// header\n")
        val heading = step(Heading(File("$MARK/header.txt")))

        val alone = ask("fine\nflagged\n", listOf(step(Flagging())), root)
        val moved = ask("fine\nflagged\n", listOf(step(Flagging()), heading), root)

        assertThat(alone.lints).containsExactly(ToolFinding("no-flag", "flagged here", "$root/src/A.kt", 2, 0, UNCORRECTED))
        assertThat(moved.lints).containsExactly(ToolFinding("no-flag", "flagged here", "$root/src/A.kt", 3, 0, UNCORRECTED))
        assertThat(moved.rewrite!!.content).isEqualTo("// header\nfine\nflagged\n")
    }

    @Test
    fun `drops a step's exception if a later step rewrites the offending code`() {
        val reply = ask("flagged\n", listOf(step(Flagging()), step(Unflagging())))

        assertThat(reply.outcome).isEqualTo(ToolOutcome.TOLD)
        assertThat(reply.findings).isEmpty()
        assertThat(reply.rewrite!!.content).isEqualTo("fine\n")
    }

    @Test
    fun `reports a step failure for any other exception`() {
        val reply = ask("fine\n", listOf(step(Throwing()), step(EndWithNewlineStep.create())))

        assertThat(reply.failed).containsExactly(ToolFinding("throwing", "java.lang.IllegalStateException: not source yet", FILE, 0, 0, FAILED))
        assertThat(reply.outcome).isEqualTo(ToolOutcome.UNSURE)
        assertThat(reply.lints).isEmpty()
    }

    @Test
    fun `reports a step failure when the step can't report its findings`() {
        val reply = ask("fine\n", listOf(step(Unreporting())))

        assertThat(reply.failed).containsExactly(ToolFinding("unreporting", "java.lang.IllegalStateException: cannot check", FILE, 0, 0, FAILED))
        assertThat(reply.lints).isEmpty()
    }

    @Test
    fun `reads marked files from the checkout unless the request specifies another location`() {
        val root = temporary.resolve("tool").createDirectories().toRealPath()
        root.resolve("header.txt").writeText("// in the checkout\n")
        val elsewhere = temporary.resolve("header.txt").createFile().also { it.writeText("// elsewhere\n") }
        val heading = Heading(File("$MARK/header.txt"))

        val redirected = ask("fine\n", listOf(step(heading, mapOf("header.txt" to elsewhere.toString()))), root)

        assertThat(ask("fine\n", listOf(step(heading)), root).rewrite!!.content).isEqualTo("// in the checkout\nfine\n")
        assertThat(redirected.rewrite!!.content).isEqualTo("// elsewhere\nfine\n")
    }

    @Test
    fun `reuses a step until a settings file changes content, then reloads it`() {
        val root = temporary.resolve("tool").createDirectories().toRealPath()
        val header = root.resolve("header.txt")
        val steps = listOf(step(Remembering(File("$MARK/header.txt"))))
        val tool = SpotlessTool()

        fun ask(holds: String): String =
            tool.analyze(request("fine\n", steps, root, "\n", mapOf("$root/settings" to holds))).rewrite!!.content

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
        val unread = SpotlessSettings.Step("ktlint", "ktlint", ByteArray(4), emptyMap(), null, emptyList())

        val reply = ask("fine\n", listOf(unread))

        assertThat(reply.outcome).isEqualTo(ToolOutcome.UNABLE)
        assertThat(reply.note).startsWith("ktlint: ")
        assertThat(reply.rewrite).isNull()
    }

    @Test
    fun `passes a step its own file and gives the other steps the original path`() {
        val copy = temporary.resolve("copy.txt").createFile()
        copy.writeText("what the copy holds\n")

        val reply = ask("the content\n", listOf(step(Reading(), file = copy.toString()), step(Naming())))

        assertThat(reply.rewrite!!.content).isEqualTo("/checkout/src/A.kt\nwhat the copy holds\n")
        assertThat(reply.rewrite!!.by).containsExactly("reading", "naming").inOrder()
    }

    @Test
    fun `closing the tool tries every cached step even if one fails to close`() {
        val tool = SpotlessTool()
        val steps = listOf(step(Closing("closing one", fails = true)), step(Closing("closing two", fails = false)))
        tool.analyze(request("fine\n", steps, Path.of("/checkout"), "\n"))
        val before = closed.filter { it.startsWith("closing ") }

        tool.close()

        assertThat(before).isEmpty()
        assertThat(closed).containsAtLeast("closing one", "closing two")
    }

    @Test
    fun `evicts steps for other formats when the cache fills up`() {
        val tool = SpotlessTool()

        fun ask(index: Int) {
            tool.analyze(request("fine\n", listOf(step(Closing("kept $index", fails = false))), Path.of("/checkout"), "\n"))
        }
        repeat(64, ::ask)
        val within = closed.count { it.startsWith("kept ") }

        ask(64)

        assertThat(within).isEqualTo(0)
        assertThat(closed.count { it.startsWith("kept ") }).isEqualTo(64)
        assertThat(closed).doesNotContain("kept 64")
    }

    @Test
    fun `older Spotless steps that lack reporting still rewrite content without reporting findings`() {
        val reply = ask("fine  \n", listOf(step(Outdated())))

        assertThat(reply.outcome).isEqualTo(ToolOutcome.TOLD)
        assertThat(reply.rewrite!!.content).isEqualTo("fine\n")
        assertThat(reply.findings).isEmpty()
    }

    @Test
    fun `reports a failed step without lints when reporting throws a linkage error`() {
        val reply = ask("fine\n", listOf(step(Misreporting())))

        assertThat(reply.outcome).isEqualTo(ToolOutcome.UNSURE)
        assertThat(reply.failed.map { it.rule to it.message.substringAfter(": ") })
            .containsExactly("misreporting" to "reports in a way that does not link")
        assertThat(reply.lints).isEmpty()
    }

    @Test
    fun `preserves the primitive type when deserializing a step`() {
        val reply = ask("fine\n", listOf(step(Typed())))

        assertThat(reply.outcome).isEqualTo(ToolOutcome.TOLD)
        assertThat(reply.rewrite!!.content).isEqualTo("int fine\n")
    }

    @Test
    fun `an out-of-memory error in a step fails the request instead of reporting a step failure`() {
        val failure = assertThrows<OutOfMemoryError> { ask("fine\n", listOf(step(Exhausting()))) }

        assertThat(failure).hasMessageThat().isEqualTo("no memory left")
    }

    @Test
    fun `keeps no named environments to count, trim or release`() {
        val tool = SpotlessTool()
        tool.analyze(request("fine\n", listOf(step(EndWithNewlineStep.create())), Path.of("/checkout"), "\n"))

        assertThat(tool.count()).isEqualTo(0)
        assertThat(tool.trim(Duration.ZERO)).isEqualTo(0)
        assertThat(tool.release(listOf(""))).isEqualTo(0)
    }
}
