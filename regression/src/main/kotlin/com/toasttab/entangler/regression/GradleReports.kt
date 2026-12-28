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

package com.toasttab.entangler.regression

import org.w3c.dom.Element
import org.w3c.dom.NodeList
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory

internal fun detektReport(path: Path, worktree: Path): Map<String, Set<Finding>> =
    elements(path, "file")
        .flatMap { file ->
            val name = relative(worktree, worktree, file.getAttribute("name"))
            file
                .getElementsByTagName("error")
                .elements()
                .filter { it.getAttribute("severity") == "error" }
                .map { name to Finding(it.getAttribute("source").substringAfterLast('.'), it.number("line"), it.number("column")) }
        }
        .groupBy({ it.first }, { it.second })
        .mapValues { it.value.toSet() }

internal fun lintReport(path: Path, worktree: Path, module: String): Map<String, Set<Finding>> =
    elements(path, "issue")
        .filter { it.getAttribute("severity") in LINT_ERRORS }
        .mapNotNull { issue -> issue.childNodes.elements().firstOrNull { it.tagName == "location" }?.let { issue to it } }
        .groupBy(
            { (_, location) -> relative(worktree, worktree.resolve(module), location.getAttribute("file")) },
            { (issue, location) -> Finding(issue.getAttribute("id"), location.number("line"), location.number("column")) },
        )
        .mapValues { it.value.toSet() }

private fun elements(path: Path, tag: String): List<Element> =
    DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(path.toFile()).getElementsByTagName(tag).elements()

private fun NodeList.elements(): List<Element> =
    (0 until length).mapNotNull { item(it) as? Element }

private fun Element.number(attribute: String): Int =
    getAttribute(attribute).toIntOrNull() ?: 0

private fun relative(worktree: Path, base: Path, name: String): String =
    worktree.relativize(base.resolve(name).normalize()).toString()

private val LINT_ERRORS = setOf("Error", "Fatal")
