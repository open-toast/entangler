package com.toasttab.entangler.bridge.detekt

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
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.ServiceLoader

@OptIn(ExperimentalCompilerApi::class, KaPlatformInterface::class)
internal class CompilerPlugins(
    jars: List<String>,
    options: List<String>,
    configuration: CompilerConfiguration,
    load: Boolean
) : KotlinCompilerPluginsProvider,
    AutoCloseable {
    private val loader =
        URLClassLoader(LOADER, jars.map { Path.of(it).toUri().toURL() }.toTypedArray(), CompilerPluginRegistrar::class.java.classLoader)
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

    companion object {
        fun threw(failure: Throwable): Boolean =
            generateSequence(failure) { it.cause }.take(CAUSES).any { cause -> cause.stackTrace.any { it.classLoaderName == LOADER } }
    }
}

private const val LOADER = "compiler plugins"
private const val OPTION = "plugin:"
private const val CAUSES = 20

private val UNUSED = setOf("kotlin.scripting")

private val NEEDED_AGAINST =
    mapOf(
        "org.jetbrains.kotlin.parcelize" to setOf("ABSTRACT_MEMBER_NOT_IMPLEMENTED", "ABSTRACT_CLASS_MEMBER_NOT_IMPLEMENTED"),
        "androidx.compose.compiler.plugins.kotlin" to emptySet()
    )
