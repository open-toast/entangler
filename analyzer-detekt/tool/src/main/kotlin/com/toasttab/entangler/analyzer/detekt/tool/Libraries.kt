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

import org.jetbrains.kotlin.metadata.ProtoBuf
import org.jetbrains.kotlin.metadata.builtins.BuiltInsBinaryVersion
import org.jetbrains.kotlin.metadata.deserialization.NameResolver
import org.jetbrains.kotlin.metadata.deserialization.NameResolverImpl
import org.jetbrains.kotlin.metadata.jvm.deserialization.JvmProtoBufUtil
import org.jetbrains.kotlin.metadata.jvm.deserialization.ModuleMapping
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.serialization.deserialization.builtins.BuiltInSerializerProtocol
import org.jetbrains.org.objectweb.asm.AnnotationVisitor
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassVisitor
import org.jetbrains.org.objectweb.asm.Opcodes
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readBytes

internal class Libraries(
    private val classpath: List<String>
) {
    private val entries by lazy { classpath.map(Path::of).mapNotNull(::entry) }
    private val names = HashMap<String, Set<String>>()

    fun declares(file: KtFile, name: String): Boolean {
        val imports = file.importDirectives
        val whole = imports.filter { it.isAllUnder }.mapNotNull { it.importedFqName }
        val named = imports.filter { !it.isAllUnder && it.importedName?.asString() == name }.mapNotNull { it.importedFqName }
        val packages = listOf(file.packageFqName.asString()) + whole.map { it.asString() } + DEFAULT_IMPORTS
        return packages.any { declares(it, name) } ||
            whole.any(::inside) ||
            named.any { declares(it.parent().asString(), it.shortName().asString()) || inside(it.parent()) }
    }

    @Synchronized
    fun declares(named: String, name: String): Boolean =
        name in names.getOrPut(named) { declared(named) } || jdk("${named.replace('.', '/')}/$name.class")

    private fun inside(qualifier: FqName): Boolean =
        generateSequence(qualifier) { it.parent() }
            .takeWhile { !it.isRoot }
            .any { declares(it.parent().asString(), it.shortName().asString()) }

    private fun declared(named: String): Set<String> {
        val directory = named.replace('.', '/')
        val holding = entries.filter { named in it.packages || named in it.parts }
        val parts = holding.flatMapTo(HashSet()) { it.parts[named].orEmpty() }
        val found = HashSet<String>()
        for (entry in entries) {
            val wanted = parts.filter { part -> part.substringBeforeLast('/', "").replace('/', '.') in entry.packages }
            if (entry !in holding && wanted.isEmpty()) {
                continue
            }
            read(entry.path, directory, wanted) { file, bytes ->
                when {
                    bytes == null -> found += file.removeSuffix(CLASS)
                    file.endsWith(BUILTINS) -> found += builtIns(bytes, directory)
                    else -> found += topLevel(bytes)
                }
            }
        }
        return found
    }

    private fun read(path: Path, directory: String, parts: List<String>, found: (String, ByteArray?) -> Unit) {
        val builtIns = BuiltInSerializerProtocol.getBuiltInsFilePath(FqName(directory.replace('/', '.')))
        if (path.isDirectory()) {
            val within = path.resolve(directory)
            if (within.isDirectory()) {
                Files.newDirectoryStream(within, "*$CLASS").use { files -> files.forEach { found(it.name, null) } }
            }
            (parts.map { "$it$CLASS" } + builtIns).map(path::resolve).filter { it.isRegularFile() }.forEach { found(it.name, it.readBytes()) }
            return
        }
        ZipFile(path.toFile()).use { jar ->
            val prefix = if (directory.isEmpty()) "" else "$directory/"
            jar
                .stream()
                .map { it.name }
                .filter { it.startsWith(prefix) && it.endsWith(CLASS) && it.indexOf('/', prefix.length) < 0 }
                .forEach { found(it.substring(prefix.length), null) }
            (parts.map { "$it$CLASS" } + builtIns).forEach { file ->
                jar.getEntry(file)?.let { found(file, jar.getInputStream(it).use { bytes -> bytes.readBytes() }) }
            }
        }
    }

    private fun jdk(file: String): Boolean =
        ClassLoader.getPlatformClassLoader().getResource(file) != null
}

private class Entry(
    val path: Path,
    val packages: Set<String>,
    val parts: Map<String, Set<String>>
)

private val DEFAULT_IMPORTS =
    listOf(
        "kotlin",
        "kotlin.annotation",
        "kotlin.collections",
        "kotlin.ranges",
        "kotlin.sequences",
        "kotlin.text",
        "kotlin.io",
        "kotlin.comparisons",
        "kotlin.jvm",
        "java.lang",
    )

private const val CLASS = ".class"
private const val BUILTINS = ".${BuiltInSerializerProtocol.BUILTINS_FILE_EXTENSION}"
private const val MODULE = ".${ModuleMapping.MAPPING_FILE_EXT}"
private const val META_INF = "META-INF"
private const val METADATA = "Lkotlin/Metadata;"
private const val DATA = "d1"
private const val STRINGS = "d2"

private fun entry(path: Path): Entry? =
    when {
        path.isDirectory() -> directory(path)
        path.isRegularFile() -> jar(path)
        else -> null
    }

private fun directory(root: Path): Entry {
    val files =
        Files.walk(root).use { walked ->
            walked.filter { it.isRegularFile() }.map { root.relativize(it).joinToString("/") }.toList()
        }
    val markers = files.filter(::marker).map { root.resolve(it).readBytes() }
    return Entry(root, packages(files), parts(markers))
}

private fun jar(path: Path): Entry =
    ZipFile(path.toFile()).use { jar ->
        val files = jar.stream().filter { !it.isDirectory }.map { it.name }.toList()
        val markers = files.filter(::marker).map { file -> jar.getInputStream(jar.getEntry(file)).use { it.readBytes() } }
        Entry(path, packages(files), parts(markers))
    }

private fun marker(file: String): Boolean =
    file.startsWith("$META_INF/") && file.endsWith(MODULE) && file.indexOf('/', META_INF.length + 1) < 0

private fun packages(files: List<String>): Set<String> =
    files
        .filter { it.endsWith(CLASS) || it.endsWith(BUILTINS) }
        .mapTo(HashSet()) { it.substringBeforeLast('/', "").replace('/', '.') }

private fun parts(markers: List<ByteArray>): Map<String, Set<String>> {
    val found = HashMap<String, MutableSet<String>>()
    for (marker in markers) {
        val mapping =
            ModuleMapping.loadModuleMapping(marker, "", skipMetadataVersionCheck = true, isJvmPackageNameSupported = true) {}
        mapping.packageFqName2Parts.forEach { (named, parts) -> found.getOrPut(named) { HashSet() } += parts.parts }
    }
    return found
}

private fun topLevel(bytes: ByteArray): Set<String> {
    var data: Array<String>? = null
    var strings: Array<String>? = null
    val reading =
        object : ClassVisitor(Opcodes.API_VERSION) {
            override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                if (descriptor != METADATA) {
                    return null
                }
                return object : AnnotationVisitor(Opcodes.API_VERSION) {
                    override fun visitArray(name: String): AnnotationVisitor? {
                        val values = ArrayList<String>()
                        return object : AnnotationVisitor(Opcodes.API_VERSION) {
                            override fun visit(unnamed: String?, value: Any) {
                                values += value as String
                            }

                            override fun visitEnd() {
                                when (name) {
                                    DATA -> data = values.toTypedArray()
                                    STRINGS -> strings = values.toTypedArray()
                                }
                            }
                        }.takeIf { name == DATA || name == STRINGS }
                    }
                }
            }
        }
    ClassReader(bytes).accept(reading, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    val held = data?.takeIf { it.isNotEmpty() } ?: return emptySet()
    val named = strings ?: return emptySet()
    val (resolver, fragment) = JvmProtoBufUtil.readPackageDataFrom(held, named)
    return named(resolver, fragment)
}

private fun builtIns(bytes: ByteArray, directory: String): Set<String> {
    val stream = ByteArrayInputStream(bytes)
    BuiltInsBinaryVersion.readFrom(stream)
    val fragment = ProtoBuf.PackageFragment.parseFrom(stream, BuiltInSerializerProtocol.extensionRegistry)
    val resolver = NameResolverImpl(fragment.strings, fragment.qualifiedNames)
    val prefix = if (directory.isEmpty()) "" else "$directory/"
    val classes =
        fragment.class_List
            .map { resolver.getQualifiedClassName(it.fqName) }
            .filter { it.startsWith(prefix) && '.' !in it }
            .map { it.removePrefix(prefix) }
    return classes.toSet() + named(resolver, fragment.`package`)
}

private fun named(resolver: NameResolver, fragment: ProtoBuf.Package): Set<String> =
    (fragment.functionList.map { it.name } + fragment.propertyList.map { it.name } + fragment.typeAliasList.map { it.name })
        .mapTo(HashSet(), resolver::getString)
