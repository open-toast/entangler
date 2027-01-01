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

import com.toasttab.entangler.analyzer.api.Build
import com.toasttab.entangler.analyzer.api.Checkout
import com.toasttab.entangler.analyzer.api.ClassListing
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.LintOptions
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.Scratch
import com.toasttab.entangler.analyzer.api.SourceFacts
import com.toasttab.entangler.analyzer.api.SourceKind
import com.toasttab.entangler.analyzer.api.TestFolders
import com.toasttab.entangler.analyzer.api.ToolHalves
import com.toasttab.entangler.analyzer.api.ToolPool
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

internal class ScriptedTools<S : Any>(
    private val kept: Int
) : ToolPool<S>,
    ToolHalf<S> {
    var reply: (ToolRequest<S>) -> ToolReply = { told() }

    val requests = mutableListOf<ToolRequest<S>>()

    val trimmed = mutableListOf<Duration>()

    val released = mutableListOf<List<String>>()

    private val users = mutableSetOf<String>()

    override fun <T> ask(user: String, name: String, classpath: List<Path>, call: (ToolHalf<S>) -> T): T {
        users += user
        return call(this)
    }

    override fun <T : Any> askCreated(user: String, call: (ToolHalf<S>) -> T): List<T> =
        if (user in users) listOf(call(this)) else emptyList()

    override fun analyze(request: ToolRequest<S>): ToolReply {
        requests += request
        return reply(request)
    }

    override fun trim(idle: Duration): Int {
        trimmed += idle
        return kept
    }

    override fun release(environments: List<String>): Int {
        released += environments
        return kept
    }

    override fun count(): Int =
        kept
}

internal const val LOCK_STATE = 17

internal fun heldLock(pid: String): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { lock ->
        lock.writeByte(3)
        lock.writeLong(1)
        lock.writeLong(2)
        lock.writeByte(3)
        lock.writeInt(49_546)
        lock.writeLong(3)
        lock.writeUTF(pid)
        lock.writeUTF("")
    }
    return bytes.toByteArray()
}

internal fun told(findings: List<ToolFinding> = emptyList(), note: String? = null, reused: Boolean = false): ToolReply =
    ToolReply(ToolOutcome.TOLD, note, findings, emptyList(), null, reused)

internal class SteeredBuild(
    private val real: Build
) : Build by real {
    var usual: ModuleClasspath? = null

    var variants: Map<String, ModuleClasspath> = emptyMap()

    var asked: List<ModuleClasspath> = emptyList()

    var differing: List<String>? = emptyList()

    var built: Map<String, Path> = emptyMap()

    var reread: () -> Unit = {}

    val rereads = mutableListOf<String?>()

    override fun classpath(checkout: Checkout, module: String, sources: String): ModuleClasspath? =
        usual ?: real.classpath(checkout, module, sources)

    override fun classpath(checkout: Checkout, module: String, sources: String, variant: String): ModuleClasspath? =
        variants[variant]

    override fun compiled(checkout: Checkout, module: String, task: String): ModuleClasspath? =
        usual?.takeIf { it.task == task } ?: variants.values.firstOrNull { it.task == task } ?: real.compiled(checkout, module, task)

    override fun reread(checkout: Checkout, module: String, sources: String, task: String?) {
        rereads += task
        reread()
        real.reread(checkout, module, sources, task)
    }

    override fun asked(checkout: Checkout, module: String, sources: String): List<ModuleClasspath> =
        asked

    override fun differing(checkout: Checkout): List<String> =
        differing ?: real.differing(checkout)

    override fun built(checkout: Checkout, relPath: String): Path? =
        built[relPath] ?: real.built(checkout, relPath)
}

internal class SteeredHost(
    private val real: Host,
    override val build: SteeredBuild,
    pool: ScriptedTools<*>
) : Host by real {
    val released = mutableListOf<String>()

    var trims = 0

    override val tools =
        object : ToolHalves {
            override val directory = real.tools.directory

            @Suppress("UNCHECKED_CAST")
            override fun <S : Any> pool(settings: Class<S>): ToolPool<S> =
                pool as ToolPool<S>
        }

    override val scratch =
        object : Scratch by real.scratch {
            override fun release(key: String) {
                released += key
                real.scratch.release(key)
            }

            override fun trim() {
                trims++
                real.scratch.trim()
            }
        }
}

internal fun compiledAgainst(root: Path, module: String, entries: List<Path>, stamp: String): ModuleClasspath =
    ModuleClasspath(
        module = module,
        test = false,
        android = false,
        boot = emptyList(),
        entries = entries,
        friends = emptyList(),
        compileTarget = "",
        manifest = null,
        lint =
        LintOptions(
            emptyList(),
            warningsAsErrors = false,
            checkTestSources = false,
            severities = emptyMap(),
            ignoreTestSources = false,
            ignoreTestFixtures = false,
        ),
        origin = root.resolve("$module/build/model"),
        stamp = stamp,
        sources = listOf(root.resolve("$module/src/main/kotlin")),
        compiled = 0,
        uses = emptyList(),
        modeled = true,
        checks = emptyList(),
        variant = "debug",
        library = false,
        facts = sourcesOfKind(SourceKind.MAIN),
        unbuilt = emptyList(),
        stale = emptyList(),
        generates = null,
        classes = ClassListing.of(entries, LONG_AFTER),
        built = emptyList(),
        resources = emptyList(),
        assumed = null,
    )

internal val LONG_AFTER: Instant = Instant.parse("2100-01-01T00:00:00Z")

internal fun sourcesOfKind(kind: SourceKind): SourceFacts =
    SourceFacts(kind, emptyList(), emptyList(), null, emptyList(), TestFolders.NONE, emptyList())

internal fun compiledPackage(classes: Path): Path {
    val nested = classes.resolve("app/deep").createDirectories()
    nested.resolve("Kept.class").writeText("kept")
    nested.resolve("Gone.class").writeText("gone")
    return nested
}

internal val RECOMPILES: List<(Path) -> Unit> =
    listOf(
        { nested -> nested.resolve("Gone.class").deleteExisting() },
        { nested ->
            nested.resolve("Kept.class").deleteExisting()
            nested.resolve("Kept.class").writeText("kept, compiled again")
        },
        { nested -> nested.resolve("Added.class").writeText("added") },
    )
