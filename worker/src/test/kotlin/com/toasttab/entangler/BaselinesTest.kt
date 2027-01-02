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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.BaselineIndex
import com.toasttab.entangler.analyzer.detekt.detektBaseline
import com.toasttab.entangler.analyzer.lint.lintBaseline
import com.toasttab.entangler.engine.BaselineSlices
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.EOFException
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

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

private const val MODULE_LINT =
    """<?xml version="1.0" encoding="UTF-8"?>
<issues format="6" by="lint 9.5.1" type="baseline" client="gradle" variant="all" version="9.5.1">

    <issue
        id="SdCardPath"
        message="one"
        errorLine1="    val path = &quot;/sdcard&quot;">
        <location
            file="src/main/java/Foo.kt"
            line="3"
            column="16"/>
    </issue>

    <issue
        id="Other"
        message="two">
        <location
            file="src/main/java/Bar.kt"
            line="5"
            column="1"/>
    </issue>

</issues>
"""

private val FILES = listOf("Foo.kt", "Bar.kt")

class BaselinesTest(
    @TempDir temporary: Path
) {
    private val directory = temporary.resolve("baselines").createDirectories()
    private val baselines = BaselineSlices(directory.resolve("scratch"), Disk(SPANS, Duration.ZERO, UNUSED, ::monotonic, Instant::now))

    @Test
    fun `detekt copies only ids that name the file byte for byte`() {
        val baseline = directory.resolve("detekt.xml").also { it.writeText(DETEKT) }

        val slice = baselines.slice(baseline, "Foo.kt", ::detektBaseline).readText()

        assertThat(slice).contains("<ID>LongMethod:Foo.kt:Foo${'$'}fun run(a: Map&lt;String, Int&gt;)</ID>")
        assertThat(slice).contains("<ID>MagicNumber:Foo.kt:Foo${'$'}7</ID>")
        assertThat(slice).doesNotContain("Bar.kt")
        assertThat(slice).contains("<SmellBaseline>")
    }

    @Test
    fun `preserves entry bytes for files with non-ASCII names`() {
        val entry = "<ID>MagicNumber:Café.kt:Café${'$'}naïve(): Int</ID>"
        val baseline = directory.resolve("detekt.xml").also { it.writeText(DETEKT.replace("<ID>MagicNumber:Bar.kt:Bar${'$'}5</ID>", entry)) }

        val slice = baselines.slice(baseline, "Café.kt", ::detektBaseline).readText()

        assertThat(slice).contains(entry)
        assertThat(slice).doesNotContain("Foo.kt")
    }

    @Test
    fun `skips slicing if an indexed entry is past the end of the baseline`() {
        val baseline = directory.resolve("detekt.xml").also { it.writeText("<SmellBaseline>") }
        val beyond = BaselineIndex(ByteArray(0), ByteArray(0), mapOf("Foo.kt" to listOf(4L..40L)))

        val refused = assertThrows<EOFException> { baselines.slice(baseline, "Foo.kt") { beyond } }

        assertThat(refused).hasMessageThat().isEqualTo("the baseline ends at 15, before the entry's end at 41")
    }

    @Test
    fun `detekt returns an empty baseline for a file with no entries`() {
        val baseline = directory.resolve("detekt.xml").also { it.writeText(DETEKT) }

        assertThat(baselines.slice(baseline, "Other.kt", ::detektBaseline).readText()).doesNotContain("<ID>")
    }

    @Test
    fun `files with no entries share one slice`() {
        val baseline = directory.resolve("detekt.xml").also { it.writeText(DETEKT) }

        assertThat(baselines.slice(baseline, "Another.kt", ::detektBaseline)).isEqualTo(baselines.slice(baseline, "Other.kt", ::detektBaseline))
        assertThat(baselines.slice(baseline, "Foo.kt", ::detektBaseline)).isNotEqualTo(baselines.slice(baseline, "Other.kt", ::detektBaseline))
    }

    @Test
    fun `lint keeps every issue with a location in the file`() {
        val baseline = directory.resolve("lint.xml").also { it.writeText(LINT) }

        val slice = baselines.slice(baseline, "Foo.kt", ::lintBaseline).readText()

        assertThat(slice).contains("id=\"SdCardPath\"")
        assertThat(slice).contains("id=\"NewApi\"")
        assertThat(slice).doesNotContain("id=\"Other\"")
        assertThat(slice).contains("<issues format=\"6\" by=\"lint 9.5.1\" type=\"baseline\">")
        assertThat(slice).contains("</issues>")
    }

    @Test
    fun `keeps lint issues for all files with the same name in the module's baseline slice`() {
        val baseline = directory.resolve("lint-baseline.xml").also { it.writeText(MODULE_LINT) }

        val slice = baselines.slice(baseline, "Foo.kt", ::lintBaseline).readText()

        assertThat(slice).contains("id=\"SdCardPath\"")
        assertThat(slice).contains("file=\"src/main/java/Foo.kt\"")
        assertThat(slice).doesNotContain("id=\"Other\"")
        assertThat(slice).startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<issues format=\"6\" by=\"lint 9.5.1\" type=\"baseline\"")
        assertThat(slice).endsWith("</issues>\n")
        assertThat(baselines.slice(baseline, "Other.kt", ::lintBaseline).readText()).doesNotContain("<issue\n")
    }

    @Test
    fun `concurrent requests for the same slices read identical contents`() {
        val baseline = directory.resolve("detekt.xml").also { it.writeText(DETEKT) }
        val alone = BaselineSlices(directory.resolve("alone"), Disk(SPANS, Duration.ZERO, UNUSED, ::monotonic, Instant::now))
        val expected = List(64) { alone.slice(baseline, FILES[it % 2], ::detektBaseline).readText() }
        val threads = Executors.newFixedThreadPool(16)

        val slices =
            threads
                .invokeAll(
                    List(64) {
                        Callable { baselines.slice(baseline, FILES[it % 2], ::detektBaseline).readText() }
                    }
                )
                .map { it.get() }
        threads.shutdown()

        assertThat(slices).isEqualTo(expected)
    }

    @Test
    fun `excludes detekt entries with no file or no closing tag from all file slices`() {
        val odd =
            DETEKT.replace(
                "<ID>MagicNumber:Bar.kt:Bar${'$'}5</ID>",
                "<ID>NoFileNamed</ID>"
            ).replace("</CurrentIssues>", "<ID>MagicNumber:Foo.kt:Unclosed")
        val baseline = directory.resolve("detekt.xml").also { it.writeText(odd) }

        val slice = baselines.slice(baseline, "Foo.kt", ::detektBaseline).readText()

        assertThat(slice).contains("<ID>MagicNumber:Foo.kt:Foo${'$'}7</ID>")
        assertThat(slice).doesNotContain("NoFileNamed")
        assertThat(slice).doesNotContain("Unclosed")
    }
}
