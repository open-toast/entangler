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

package com.toasttab.entangler.sync

import org.gradle.api.file.FileCollection
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.function.Consumer

/**
 * Use the original inputs for Android Gradle plugin 9.5.1 identity transforms. They pass existing files through but fail on
 * a missing jar and return an empty directory for a missing classes directory.
 */
internal fun files(libraries: FileCollection): List<File> =
    linkedSetOf<File>().also { placed(libraries, it) }.toList()

internal class Unwritten(
    val file: File
) : Exception("$file is not written, and what Gradle transforms it to is not known until it is")

private fun placed(collection: FileCollection, into: MutableSet<File>) {
    val parts = parts(collection)
    val visit =
        collection.field(ARTIFACTS)?.let { held ->
            held.javaClass.methods.firstOrNull { it.name == VISIT && it.parameterCount == 2 }?.let {
                held to
                    it
            }
        }
    when {
        parts != null -> parts.forEach { placed(it, into) }
        visit != null -> into += selected(visit.first, visit.second)
        else -> into += collection.files
    }
}

private fun parts(collection: FileCollection): List<FileCollection>? {
    if (!implements(collection.javaClass, COMPOSITE)) {
        return null
    }
    val parts = mutableListOf<FileCollection>()
    val visit =
        generateSequence<Class<*>>(collection.javaClass) { it.superclass }
            .firstNotNullOf { type -> type.declaredMethods.firstOrNull { it.name == PARTS } }
    call(visit, collection, Consumer<FileCollection> { parts += it })
    return parts
}

private fun selected(artifacts: Any, visit: Method): List<File> {
    val visitor = visit.parameterTypes.first()
    val sets = mutableListOf<Triple<Any, List<File>, List<Throwable>>>()
    val seen = mutableListOf<File>()
    val failed = mutableListOf<Throwable>()
    val watching =
        Proxy.newProxyInstance(visitor.classLoader, arrayOf(visitor)) { _, method, given ->
            when (method.name) {
                "visitFile" -> seen += given.first() as File

                "visitFailure" -> failed += given.first() as Throwable

                "prepareForVisit" -> method.returnType.enumConstants.first { it.toString() == "Visit" }

                "endVisitCollection" -> {
                    sets += Triple(given.first(), seen.toList(), failed.toList())
                    seen.clear()
                    failed.clear()
                }

                else -> null
            }
        }
    call(visit, artifacts, watching, true)
    failed.firstOrNull()?.let { throw it }
    return sets.flatMap { (set, files, failures) -> written(set, files, failures) }
}

/**
 * A non-transform failure or more failures than missing inputs means [failed] includes a failure from outside [set].
 * Suppressing it would hide an unrelated error.
 */
private fun written(set: Any, seen: List<File>, failed: List<Throwable>): List<File> {
    val steps = set.readOrNull<Collection<Any>>(TRANSFORMED).orEmpty()
    val from = steps.map { it.read<Any>("inputArtifact").read<File>("file") }
    val unwritten = from.filterNot { it.exists() }
    val handed = steps.isNotEmpty() && steps.all(::identity) && failed.size <= unwritten.size && failed.all { it.javaClass.name == FAILED }
    return when {
        handed -> from
        failed.isNotEmpty() -> throw failed.first()
        unwritten.isNotEmpty() -> throw Unwritten(unwritten.first())
        else -> seen
    }
}

private fun identity(step: Any): Boolean =
    generateSequence(step) { it.readOrNull<Any>("previousTransformStepNode") }
        .all { it.read<Any>("transformStep").read<Any>("transform").read<Class<*>>("implementationClass").name == IDENTITY }

private const val COMPOSITE = "org.gradle.api.internal.file.CompositeFileCollection"
private const val PARTS = "visitChildren"
private const val ARTIFACTS = "artifacts"
private const val VISIT = "visitFiles"
private const val TRANSFORMED = "transformedArtifacts"
private const val FAILED = "org.gradle.api.internal.artifacts.transform.TransformException"
private const val IDENTITY = "com.android.build.gradle.internal.dependency.IdentityTransform"
