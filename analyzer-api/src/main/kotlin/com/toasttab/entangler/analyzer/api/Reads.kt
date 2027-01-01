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
    val sets = unbuilt + built.map { it.set } + resources.map { it.set } + listOfNotNull(generates, itself?.set)
    val modules = (uses + module + sets.map { it.module }).distinct()
    val tests = facts.tests.unit + facts.tests.instrumented + facts.tests.fixtures
    val made = inputs.orEmpty() + built.flatMap { it.inputs.orEmpty() } + sets.flatMap { it.sources }
    val named = facts.resources + facts.annotations + facts.backported + facts.withheld + tests + resources.map { it.jar }
    val paths = boot + entries + friends + checks + sources + stale + made + named + listOfNotNull(origin, manifest?.merged)
    return modules.any { file.startsWith(root.resolve(it).normalize()) } || paths.any(file::startsWith)
}

private const val GIT_DIRECTORY = ".git"
private val GIT_RULES = setOf(".gitignore", ".gitattributes")
