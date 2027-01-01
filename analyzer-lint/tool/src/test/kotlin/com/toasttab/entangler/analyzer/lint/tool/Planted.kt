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

package com.toasttab.entangler.analyzer.lint.tool

import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.lint.settings.LintFolders
import com.toasttab.entangler.analyzer.lint.settings.LintSettings
import com.toasttab.entangler.analyzer.lint.settings.LintSource
import com.toasttab.entangler.analyzer.shared.Leftovers
import com.toasttab.entangler.analyzer.shared.Superseded
import com.toasttab.entangler.analyzer.shared.Warnings
import java.io.File
import java.io.InputStream
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeText

private val SHARED = listOf(ToolHalf::class.java.packageName, LintSettings::class.java.packageName)

internal class SharedParent : ClassLoader(getPlatformClassLoader()) {
    private val worker = SharedParent::class.java.classLoader

    override fun loadClass(name: String, resolve: Boolean): Class<*> =
        if (name.substringBeforeLast('.') in SHARED) worker.loadClass(name) else super.loadClass(name, resolve)
}

internal class Unreadable(
    classpath: Array<URL>,
    private val hidden: String
) : URLClassLoader(classpath, SharedParent()) {
    override fun getResourceAsStream(name: String): InputStream? =
        if (name == hidden) null else super.getResourceAsStream(name)
}

internal fun checksJar(jar: Path, registry: Class<*>): Path {
    val manifest = Manifest()
    manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
    manifest.mainAttributes.putValue("Lint-Registry-v2", registry.name)
    val directory = registry.packageName.replace('.', '/')
    val classes = Path.of(registry.protectionDomain.codeSource.location.toURI()).resolve(directory)
    JarOutputStream(jar.outputStream(), manifest).use { out ->
        Files.list(classes).use { files -> files.sorted().toList() }.forEach {
            out.putNextEntry(JarEntry("$directory/${it.name}"))
            out.write(it.readBytes())
            out.closeEntry()
        }
    }
    return jar
}

internal class Unknowing(
    private val tool: LintTool
) : ToolHalf<LintSettings> by tool,
    AutoCloseable by tool {
    constructor() : this(LintTool(Leftovers(listOf("absent.SessionCache"), emptyList()), Warnings(System.err::println), ::Superseded))
}

internal class Blind(
    private val tool: LintTool
) : ToolHalf<LintSettings> by tool,
    AutoCloseable by tool {
    constructor() : this(LintTool(Leftovers.KNOWN, Warnings(System.err::println)) { _, classpath -> Superseded(listOf(Any()), classpath) })
}

internal class Unhiding(
    private val tool: LintTool
) : ToolHalf<LintSettings> by tool,
    AutoCloseable by tool {
    constructor() : this(
        LintTool(Leftovers.KNOWN, Warnings(System.err::println)) { _, classpath ->
            System.setProperty(UNHIDING_BUILT, (Integer.getInteger(UNHIDING_BUILT, 0) + 1).toString())
            Superseded(emptyList(), classpath)
        }
    )
}

internal const val UNHIDING_BUILT = "entangler.test.unhiding.built"

internal class Counting(
    private val tool: LintTool
) : ToolHalf<LintSettings> by tool,
    AutoCloseable by tool {
    constructor() : this(
        LintTool(Leftovers.KNOWN, Warnings(System.err::println)) { libraries, classpath ->
            System.setProperty(COUNTING_BUILT, (Integer.getInteger(COUNTING_BUILT, 0) + 1).toString())
            Superseded(libraries, classpath)
        }
    )
}

internal const val COUNTING_BUILT = "entangler.test.counting.built"

internal fun <T> withLint(
    loading: (Array<URL>) -> URLClassLoader = { URLClassLoader(it, SharedParent()) },
    half: String? = null,
    block: (ToolHalf<LintSettings>) -> T
): T {
    val classpath = System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).toURI().toURL() }
    return apart {
        loading(classpath.toTypedArray()).use { loader ->
            Thread.currentThread().contextClassLoader = loader
            @Suppress("UNCHECKED_CAST")
            val made =
                (half?.let { loader.loadClass(it).getConstructor().newInstance() } ?: ServiceLoader.load(ToolHalf::class.java, loader).first())
                    as ToolHalf<LintSettings>
            try {
                block(made)
            } finally {
                (made as AutoCloseable).close()
            }
        }
    }
}

/**
 * Runs [block] on a fresh platform thread because the compiler's thread locals can keep the tool's class loader alive after
 * it closes.
 *
 * When a virtual thread parks, it stores stack frames on the heap, so heap dumps list no stack roots for those frames. A
 * tool held only by the test could then appear unreachable.
 */
private fun <T> apart(block: () -> T): T {
    val results = mutableListOf<Result<T>>()
    Thread.ofPlatform().start { results += runCatching(block) }.join()
    return results.single().getOrThrow()
}

internal fun ToolHalf<LintSettings>.lintMain(
    root: Path,
    checks: Path,
    file: Path,
    content: String,
    arguments: List<String> = emptyList(),
    backported: List<Path> = emptyList(),
    others: List<Path> = emptyList(),
    manifestUnsure: String? = null,
    reported: Boolean = true,
    classes: List<Path> = emptyList(),
    environment: String = "app",
    model: Path? = null,
    synced: List<Path> = emptyList(),
    beside: Map<Path, String> = emptyMap(),
    origin: Path? = null,
): ToolReply {
    val report = root.resolve("report.xml")
    val sources = (listOf(file) + others).joinToString("\n") { "<src file=\"$it\"/>" }
    val compiled = classes.joinToString("\n") { "<classpath jar=\"$it\"/>" }
    val descriptor =
        """
        <project incomplete="true">
        <root dir="$root"/>
        <module name="app" android="false" library="false" compute_source_roots="false" desugar="full">
        $sources
        $compiled
        <lint-checks jar="$checks"/>
        </module>
        </project>
        """.trimIndent()
    val project = root.resolve("project.xml").also { it.writeText(descriptor) }
    file.parent.createDirectories()
    file.writeText(content)
    val cache = root.resolve("cache").createDirectories()
    val written = if (reported) listOf("--xml", "$report") else emptyList()
    val own = listOf("--project", "$project") + written + listOf("--quiet", "--offline", "--fullpath", "--cache-dir", "$cache")
    val settings =
        LintSettings(
            args = own + arguments,
            report = report.toString(),
            empty = root.resolve("empty").createDirectories().toString(),
            beside = beside.map { (path, text) -> LintSource(path.toString(), text) },
            checkTestSources = true,
            everyResource = false,
            manifestUnsure = manifestUnsure,
            sourceSet = "MAIN",
            resources = emptyList(),
            resourcesStamp = "",
            partial = null,
            backported = backported.map { it.toString() },
            folders = LintFolders(emptyList(), emptyList(), emptyList()),
            model = model?.toString(),
            synced = synced.map { it.toString() },
            origin = (origin ?: file).toString(),
        )
    return analyze(ToolRequest(file.toString(), content, root.toString(), environment, 2, settings))
}

internal fun told(reply: ToolReply, rule: String): List<String> =
    reply.findings.filter { it.rule == rule }.map { "${it.line} ${it.message}" }
