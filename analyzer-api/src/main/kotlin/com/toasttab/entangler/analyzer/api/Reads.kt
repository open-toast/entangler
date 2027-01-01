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

package com.toasttab.entangler.analyzer.api

import java.nio.file.Path

/**
 * Returns true if [changed], relative to the checkout at [root], matches or falls under any of [paths]. Each path can be
 * absolute or relative to the checkout.
 */
fun within(root: Path, changed: String, paths: Collection<String>): Boolean {
    val file = root.resolve(changed).normalize()
    return paths.any { file.startsWith(root.resolve(it).normalize()) }
}

/**
 * Returns true if writing [changed] relative to the checkout could change what Git reports about its files. This includes
 * files under `.git`, ignore rules and Git attributes.
 */
fun gitReads(changed: String): Boolean {
    val segments = changed.split('/')
    return GIT_DIRECTORY in segments || segments.last() in GIT_RULES
}

/**
 * Returns true if [changed], relative to the checkout at [root], is in the classpath's own module or any module it
 * references, or matches or falls under a path the classpath references.
 */
fun ModuleClasspath.holds(root: Path, changed: String): Boolean {
    val file = root.resolve(changed).normalize()
    val modules = (uses + module + sets().map { it.module }).distinct()
    return modules.any { file.startsWith(root.resolve(it).normalize()) } || paths().any(file::startsWith)
}

/**
 * Returns true if a plan using this classpath might read [changed] even when the classpath lists neither the file nor its
 * module. The path is relative to the checkout at [root].
 *
 * Checks whether a project in [wiring] contains both the file and a path listed on the classpath or in [reported]. The
 * latter lists the paths read during sync for the target project's compile tasks.
 *
 * Returns true for every file if any such path in the checkout can't be mapped to a project with its own directory, or if
 * the classpath comes from another checkout or includes class directories there. In those cases the plan's other inputs
 * can't be located reliably.
 */
fun ModuleClasspath.reaches(root: Path, changed: String, wiring: Synced, reported: Collection<String>): Boolean {
    val file = root.resolve(changed).normalize()
    val lent = (entries + friends + listOf(origin)).filter { !it.startsWith(root) && !it.toString().endsWith(JAR_FILE) }
    if (lent.isNotEmpty()) {
        return true
    }
    val here = paths() + reported.filter { !it.startsWith('/') }.map { root.resolve(it).normalize() }
    val projects = here.filter { it.startsWith(root) }.map { wiring.owner("${root.relativize(it)}/")?.dir.orEmpty() }.distinct()
    return projects.any { it.isEmpty() || file.startsWith(root.resolve(it).normalize()) }
}

private fun ModuleClasspath.sets(): List<Unbuilt> =
    unbuilt + built.map { it.set } + resources.map { it.set } + listOfNotNull(generates, itself?.set)

private fun ModuleClasspath.paths(): List<Path> {
    val tests = facts.tests.unit + facts.tests.instrumented + facts.tests.fixtures
    val made = inputs.orEmpty() + built.flatMap { it.inputs.orEmpty() } + sets().flatMap { it.sources }
    val named = facts.resources + facts.annotations + facts.backported + facts.withheld + tests + resources.map { it.jar }
    return boot + entries + friends + checks + sources + stale + made + named + listOfNotNull(origin, manifest?.merged)
}

private const val JAR_FILE = ".jar"
private const val GIT_DIRECTORY = ".git"
private val GIT_RULES = setOf(".gitignore", ".gitattributes")
