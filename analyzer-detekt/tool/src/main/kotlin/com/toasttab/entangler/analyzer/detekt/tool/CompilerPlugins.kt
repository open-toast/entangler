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
import org.jetbrains.kotlin.extensions.ExtensionPointDescriptor
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassWriter
import org.jetbrains.org.objectweb.asm.commons.ClassRemapper
import org.jetbrains.org.objectweb.asm.commons.Remapper
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap

@OptIn(ExperimentalCompilerApi::class, KaPlatformInterface::class)
internal class CompilerPlugins(
    jars: List<String>,
    options: List<String>,
    configuration: CompilerConfiguration,
    load: Boolean
) : KotlinCompilerPluginsProvider,
    AutoCloseable {
    private val loader =
        CompilerPluginLoader(jars.map { Path.of(it).toUri().toURL() }.toTypedArray(), CompilerPluginRegistrar::class.java.classLoader)
    private val extensions = mutableListOf<FirExtensionRegistrarAdapter>()
    private val disposables = mutableListOf<CompilerPluginRegistrar.PluginDisposable>()

    private val absent = mutableListOf<String?>()

    init {
        val registrars = if (load) services(CompilerPluginRegistrar::class.java) else null
        val settings = configuration.copy()
        if (registrars == null || !configure(settings, options)) {
            absent += null
        } else {
            registrars.filter { it.pluginId !in UNUSED }.forEach { register(it, settings) }
        }
    }

    fun excuses(kind: String): Boolean =
        absent.any { plugin -> NEEDED_AGAINST[plugin]?.let { kind in it } ?: true }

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

    private fun register(registrar: CompilerPluginRegistrar, settings: CompilerConfiguration) {
        try {
            val storage = CompilerPluginRegistrar.ExtensionStorage()
            with(registrar) { storage.registerExtensions(settings) }
            extensions += storage[FirExtensionRegistrarAdapter]
            disposables += storage.disposables
        } catch (_: Throwable) {
            absent += runCatching { registrar.pluginId }.getOrNull()
        }
    }

    private fun configure(settings: CompilerConfiguration, options: List<String>): Boolean {
        val processors = services(CommandLineProcessor::class.java) ?: return false
        return options.all { stated ->
            val (plugin, option) = stated.removePrefix(OPTION).split(':', limit = 2).takeIf { it.size == 2 } ?: return@all false
            val processor = processors.firstOrNull { it.pluginId == plugin && plugin !in UNUSED } ?: return@all true
            val declared = processor.pluginOptions.firstOrNull { it.optionName == option.substringBefore('=') } ?: return@all true
            runCatching { processor.processOption(declared, option.substringAfter('=', ""), settings) }.isSuccess
        }
    }

    private fun <T : Any> services(type: Class<T>): List<T>? =
        try {
            ServiceLoader.load(type, loader).filter { it.javaClass.classLoader === loader }
        } catch (_: Throwable) {
            null
        }
}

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

/**
 * Loading Compose makes the compiler treat a composable function in source and its compiled copy on the classpath as separate
 * candidates, making calls ambiguous.
 */
private val UNUSED = setOf("kotlin.scripting", "androidx.compose.compiler.plugins.kotlin")

private val NEEDED_AGAINST =
    mapOf(
        "org.jetbrains.kotlin.parcelize" to setOf("ABSTRACT_MEMBER_NOT_IMPLEMENTED", "ABSTRACT_CLASS_MEMBER_NOT_IMPLEMENTED")
    )
