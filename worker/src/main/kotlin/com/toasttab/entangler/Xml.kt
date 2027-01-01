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

package com.toasttab.entangler

import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory

internal fun parseXml(file: Path): Element =
    parser().parse(file.toFile()).documentElement

internal fun parseXml(bytes: ByteArray): Element =
    parser().parse(ByteArrayInputStream(bytes)).documentElement

private fun parser(): DocumentBuilder {
    val factory = DocumentBuilderFactory.newInstance()
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    return factory.newDocumentBuilder()
}

internal fun Element.children(name: String): List<Element> =
    generateSequence(firstChild) { it.nextSibling }.filterIsInstance<Element>().filter { it.tagName == name }.toList()

internal fun Element.descendants(name: String): List<Element> {
    val nodes = getElementsByTagName(name)
    return (0 until nodes.length).map { nodes.item(it) as Element }
}
