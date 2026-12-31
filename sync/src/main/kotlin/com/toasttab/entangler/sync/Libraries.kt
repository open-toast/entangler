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
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskProvider
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.function.Consumer

internal class Members(
    val parts: String,
    val artifacts: String,
    val visit: String,
    val transformed: String,
    val input: String,
    val file: String,
    val previous: String,
    val step: String,
    val transform: String,
    val implementation: String,
    val upstream: String,
)

internal val GRADLE =
    Members(
        parts = "visitChildren",
        artifacts = "artifacts",
        visit = "visitFiles",
        transformed = "transformedArtifacts",
        input = "inputArtifact",
        file = "file",
        previous = "previousTransformStepNode",
        step = "transformStep",
        transform = "transform",
        implementation = "implementationClass",
        upstream = "provider",
    )

/**
 * Use the original inputs for Android Gradle plugin 9.5.1 identity transforms. They pass existing files through but fail on
 * a missing jar and return an empty directory for a missing classes directory.
 */
internal fun files(libraries: FileCollection, members: Members): List<File> =
    linkedSetOf<File>().also { placed(libraries, members, it) }.toList()

internal fun producer(held: Any?, members: Members): String? {
    var provider = held as? Provider<*> ?: return null
    while (provider !is TaskProvider<*>) {
        provider = provider.field(members.upstream) as? Provider<*> ?: throw Unavailable(provider.javaClass, members.upstream)
    }
    return provider.name
}

internal class Unwritten(
    val file: File
) : Exception("$file is not written, and what Gradle transforms it to is not known until it is")

internal class Unavailable(
    type: Class<*>,
    member: String
) : Exception("${type.name} has no $member")

private fun placed(collection: FileCollection, members: Members, into: MutableSet<File>) {
    val parts = parts(collection, members)
    val held = collection.field(members.artifacts)
    val visit = held?.javaClass?.methods?.firstOrNull { it.name == members.visit && it.parameterCount == 2 }
    when {
        parts != null -> parts.forEach { placed(it, members, into) }

        held != null && visit != null -> into += selected(held, visit, members)

        implements(collection.javaClass, SELECTING) -> throw Unavailable(
            collection.javaClass,
            if (held ==
                null
            ) {
                members.artifacts
            } else {
                members.visit
            }
        )

        else -> into += collection.files
    }
}

private fun parts(collection: FileCollection, members: Members): List<FileCollection>? {
    if (!implements(collection.javaClass, COMPOSITE)) {
        return null
    }
    val parts = mutableListOf<FileCollection>()
    val visit =
        generateSequence<Class<*>>(collection.javaClass) { it.superclass }
            .firstNotNullOfOrNull { type -> type.declaredMethods.firstOrNull { it.name == members.parts && it.parameterCount == 1 } }
            ?: throw Unavailable(collection.javaClass, members.parts)
    call(visit, collection, Consumer<FileCollection> { parts += it })
    return parts
}

private fun selected(artifacts: Any, visit: Method, members: Members): List<File> {
    val visitor = visit.parameterTypes.first()
    VISITS.firstOrNull { name -> visitor.methods.none { it.name == name } }?.let { throw Unavailable(visitor, it) }
    val sets = mutableListOf<Triple<Any, List<File>, List<Throwable>>>()
    val seen = mutableListOf<File>()
    val failed = mutableListOf<Throwable>()
    val watching =
        Proxy.newProxyInstance(visitor.classLoader, arrayOf(visitor)) { _, method, given ->
            when (method.name) {
                FILE -> seen += given.first() as File

                FAILURE -> failed += given.first() as Throwable

                "prepareForVisit" -> method.returnType.enumConstants?.firstOrNull { it.toString() == "Visit" }

                END -> {
                    sets += Triple(given.first(), seen.toList(), failed.toList())
                    seen.clear()
                    failed.clear()
                }

                else -> null
            }
        }
    call(visit, artifacts, watching, true)
    failed.firstOrNull()?.let { throw it }
    return sets.flatMap { (set, files, failures) -> written(set, files, failures, members) }
}

/**
 * A non-transform failure or more failures than missing inputs means [failed] includes a failure from outside [set].
 * Suppressing it would hide an unrelated error.
 */
private fun written(set: Any, seen: List<File>, failed: List<Throwable>, members: Members): List<File> {
    val steps = set.readOrNull<Collection<Any>>(members.transformed)
    if (steps == null && set.javaClass.name == PROJECT_SET) {
        throw Unavailable(set.javaClass, members.transformed)
    }
    val from = steps.orEmpty().map { held<File>(held(it, members.input), members.file) }
    val unwritten = from.filterNot { it.exists() }
    val handed =
        from.isNotEmpty() &&
            steps.orEmpty().all { identity(it, members) } &&
            failed.size <= unwritten.size &&
            failed.all { it.javaClass.name == FAILED }
    return when {
        handed -> from
        failed.isNotEmpty() -> throw failed.first()
        unwritten.isNotEmpty() -> throw Unwritten(unwritten.first())
        else -> seen
    }
}

private fun identity(last: Any, members: Members): Boolean =
    generateSequence(last) { step -> step.readOrNull<Any>(members.previous) ?: first(step, members) }
        .all { held<Class<*>>(held(held(it, members.step), members.transform), members.implementation).name == IDENTITY }

private fun first(step: Any, members: Members): Any? =
    if (step.javaClass.simpleName == INITIAL) null else throw Unavailable(step.javaClass, members.previous)

private fun <T> held(owner: Any, member: String): T =
    try {
        owner.read(member)
    } catch (_: NoSuchMethodException) {
        throw Unavailable(owner.javaClass, member)
    }

private const val COMPOSITE = "org.gradle.api.internal.file.CompositeFileCollection"
private const val SELECTING = "org.gradle.api.internal.artifacts.configurations.ResolutionBackedFileCollection"
private const val PROJECT_SET = "org.gradle.api.internal.artifacts.transform.TransformedProjectArtifactSet"
private const val INITIAL = "InitialTransformStepNode"
private const val FILE = "visitFile"
private const val FAILURE = "visitFailure"
private const val END = "endVisitCollection"
private val VISITS = listOf(FILE, FAILURE, END)
private const val FAILED = "org.gradle.api.internal.artifacts.transform.TransformException"
private const val IDENTITY = "com.android.build.gradle.internal.dependency.IdentityTransform"
