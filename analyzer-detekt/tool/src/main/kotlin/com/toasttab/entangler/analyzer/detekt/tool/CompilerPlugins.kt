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

package com.toasttab.entangler.analyzer.detekt.tool

import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinCompilerPluginsProvider
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinCompilerPluginsProvider.CompilerPluginType
import org.jetbrains.kotlin.analysis.api.projectStructure.KaModule
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.KotlinCompilerVersion
import org.jetbrains.kotlin.extensions.ExtensionPointDescriptor
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassWriter
import org.jetbrains.org.objectweb.asm.commons.ClassRemapper
import org.jetbrains.org.objectweb.asm.commons.Remapper
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import kotlin.io.path.isRegularFile

/**
 * When [hides] is false, a source function and its compiled copy can both match a call. Loading Compose makes that call
 * ambiguous.
 */
@OptIn(ExperimentalCompilerApi::class, KaPlatformInterface::class)
internal class CompilerPlugins(
    jars: List<String>,
    options: List<String>,
    configuration: CompilerConfiguration,
    unloaded: String?,
    whole: Boolean,
    private val unused: Set<String>,
    private val hides: Boolean,
) : KotlinCompilerPluginsProvider,
    AutoCloseable {
    private val loader =
        CompilerPluginLoader(jars.map { Path.of(it).toUri().toURL() }.toTypedArray(), CompilerPluginRegistrar::class.java.classLoader)
    private val extensions = mutableListOf<FirExtensionRegistrarAdapter>()
    private val disposables = mutableListOf<CompilerPluginRegistrar.PluginDisposable>()
    private val left = mutableListOf<Absent>()

    val absent: List<Absent> = left

    init {
        val settings = configuration.copy()
        val unable = unloaded ?: PARTIAL.takeUnless { whole }
        val (there, gone) = jars.map(Path::of).partition { it.isRegularFile() }
        gone.forEach { left += Absent("the compiler plugin jar ${it.fileName}", GONE, null) }
        if (!whole && gone.isEmpty()) {
            left += Absent("a compiler plugin of the compile task", PARTIAL, null)
        }
        there.forEach { jar ->
            try {
                plugin(jar, options, settings, unable)
            } catch (failure: Throwable) {
                left += Absent("the compiler plugin of ${jar.fileName}", said(failure), null)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> getRegisteredExtensions(module: KaModule, extensionType: ExtensionPointDescriptor<T>): List<T> =
        if (extensionType == FirExtensionRegistrarAdapter) extensions as List<T> else emptyList()

    override fun isPluginOfTypeRegistered(module: KaModule, pluginType: CompilerPluginType): Boolean =
        false

    override fun close() {
        try {
            for (disposable in disposables) {
                try {
                    disposable.dispose()
                } catch (_: Throwable) {
                }
            }
        } finally {
            loader.close()
        }
    }

    private fun plugin(jar: Path, options: List<String>, settings: CompilerConfiguration, unable: String?) {
        val registrars = services(jar, CompilerPluginRegistrar::class.java)
        val processors = services(jar, CommandLineProcessor::class.java)
        if (registrars.isEmpty() && processors.isEmpty() && listed(jar, FORMER_REGISTRAR).none(::held)) {
            return
        }
        val id =
            registrars.firstNotNullOfOrNull { made -> made.mapCatching { it.pluginId }.getOrNull() }
                ?: processors.firstNotNullOfOrNull { made -> made.mapCatching { it.pluginId }.getOrNull() }
        if (id in unused) {
            return
        }
        val named = id?.let { "the compiler plugin $it" } ?: "the compiler plugin of ${jar.fileName}"
        val why =
            unable
                ?: UNHIDING.takeIf { id == COMPOSE && !hides }
                ?: UNCALLED.takeIf { registrars.isEmpty() }
                ?: registered(id, registrars, processors, options, settings)?.let(::said)
                ?: return
        left += Absent(named, why, NEEDED_AGAINST[id])
    }

    private fun registered(
        id: String?,
        registrars: List<Result<CompilerPluginRegistrar>>,
        processors: List<Result<CommandLineProcessor>>,
        options: List<String>,
        settings: CompilerConfiguration,
    ): Throwable? =
        try {
            val stated = options.map { it.removePrefix(OPTION) }.filter { id != null && it.substringBefore(':') == id }
            if (stated.isNotEmpty()) {
                val processor = processors.map { it.getOrThrow() }.firstOrNull { it.pluginId == id }
                stated.map { it.substringAfter(':') }.forEach { option ->
                    processor
                        ?.pluginOptions
                        ?.firstOrNull { it.optionName == option.substringBefore('=') }
                        ?.let { processor.processOption(it, option.substringAfter('=', ""), settings) }
                }
            }
            val storages =
                registrars.map { made ->
                    CompilerPluginRegistrar.ExtensionStorage().also { with(made.getOrThrow()) { it.registerExtensions(settings) } }
                }
            storages.forEach {
                extensions += it[FirExtensionRegistrarAdapter]
                disposables += it.disposables
            }
            null
        } catch (failure: Throwable) {
            failure
        }

    private fun <T : Any> services(jar: Path, type: Class<T>): List<Result<T>> =
        listed(jar, type.name).filter(::held).map { name ->
            runCatching { type.cast(loader.loadClass(name).getDeclaredConstructor().newInstance()) }
        }

    private fun held(name: String): Boolean =
        runCatching { loader.loadClass(name).classLoader }.getOrNull().let { it == null || it === loader }
}

internal class Absent(
    val plugin: String,
    val reason: String,
    val kinds: Set<String>?
) {
    val said =
        "$plugin was not loaded ($reason), " +
            if (kinds == null) "and the compiler errors it would add or remove are not known" else "so the compiler errors it adds are not told"
}

private fun listed(jar: Path, service: String): List<String> =
    ZipFile(jar.toFile()).use { zip ->
        val entry = zip.getEntry("META-INF/services/$service") ?: return emptyList()
        zip.getInputStream(entry).bufferedReader().readLines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }
    }

internal fun said(failure: Throwable): String =
    failure.toString().lineSequence().first().take(SAID_LENGTH)

private class CompilerPluginLoader(
    jars: Array<URL>,
    parent: ClassLoader
) : URLClassLoader(jars, parent) {
    private val renamed = ConcurrentHashMap<String, String>()
    private val names =
        object : Remapper() {
            override fun map(internalName: String): String =
                renamed.computeIfAbsent(internalName, ::own)
        }

    override fun findClass(name: String): Class<*> {
        val found = findResource("${name.replace('.', '/')}.class") ?: throw ClassNotFoundException(name)
        val writer = ClassWriter(0)
        ClassReader(found.openStream().use { it.readBytes() }).accept(ClassRemapper(writer, names), 0)
        val bytes = writer.toByteArray()
        return defineClass(name, bytes, 0, bytes.size)
    }

    private fun own(name: String): String {
        val bare = name.removePrefix(BUNDLED)
        val bundled = bare != name && parent.getResource("$name.class") == null && parent.getResource("$bare.class") != null
        return if (bundled) bare else name
    }
}

private const val BUNDLED = "org/jetbrains/kotlin/"
private const val OPTION = "plugin:"
private const val SAID_LENGTH = 160
private const val COMPOSE = "androidx.compose.compiler.plugins.kotlin"
private const val UNHIDING = "the setup cannot keep the compiled copies of source files from its classpath"
private const val GONE = "it is not there"
private const val PARTIAL = "not every jar of the compile task's compiler plugins is there"

private const val FORMER_REGISTRAR = "org.jetbrains.kotlin.compiler.plugin.ComponentRegistrar"
private val UNCALLED = "its jar lists no registrar that the Kotlin compiler ${KotlinCompilerVersion.VERSION} calls"

/**
 * Loading Compose makes the compiler treat a composable function in source and its compiled copy on the classpath as separate
 * candidates, making calls ambiguous.
 */
internal val UNUSED = setOf("kotlin.scripting", COMPOSE)

private val NEEDED_AGAINST: Map<String?, Set<String>> =
    mapOf(
        "org.jetbrains.kotlin.parcelize" to setOf("ABSTRACT_MEMBER_NOT_IMPLEMENTED", "ABSTRACT_CLASS_MEMBER_NOT_IMPLEMENTED"),
        COMPOSE to emptySet(),
    )
