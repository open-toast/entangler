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

package com.toasttab.entangler.analyzer.lint

import com.toasttab.entangler.analyzer.api.FileFacts
import com.toasttab.entangler.analyzer.api.MAIN_MANIFEST
import com.toasttab.entangler.analyzer.api.ManifestFacts
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.io.StringWriter
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

internal class LintManifest(
    val text: String,
    val unsure: String?,
    val reads: List<Path>
)

internal fun lintManifest(root: Path, classpath: ModuleClasspath, disk: FileFacts, seen: MutableMap<Path, String>): LintManifest? {
    val facts = classpath.manifest ?: return null
    val own = facts.sources.map { "${classpath.module}/$it" }
    val present = own.map(root::resolve).filter(disk::exists)
    val written = present.firstOrNull()?.let { file -> disk.text(file)?.let { runCatching { withFacts(it, facts) }.getOrNull() } }
    if (classpath.library && present.size <= 1) {
        val unreadable = "${present.firstOrNull()?.let(root::relativize)} cannot be read".takeIf { present.isNotEmpty() && written == null }
        return LintManifest(written ?: bare(facts), unreadable, own.map(root::resolve))
    }
    val merging = own + if (classpath.library) emptyList() else classpath.uses.map { "$it/$MAIN_MANIFEST" }
    val merged = facts.merged?.takeIf(disk::exists)
    val unsure =
        if (merged == null) {
            "no build has merged the manifests of ${classpath.module}"
        } else {
            val held = "${disk.stamp(merged)}#${disk.identity(merging.map(facts.root::resolve))}"
            val later = merging.firstOrNull { facts.root.resolve(it).toFile().lastModified() > merged.toFile().lastModified() }
            if (later == null) {
                seen[merged] = held
            }
            val other = merging.firstOrNull { disk.identity(listOf(root.resolve(it))) != disk.identity(listOf(facts.root.resolve(it))) }
            (other ?: later.takeIf { seen[merged] != held })?.let { "$it has changed since a build merged it" }
        }
    return LintManifest(merged?.let(disk::text) ?: written ?: bare(facts), unsure, merging.map(root::resolve) + listOfNotNull(facts.merged))
}

private fun bare(facts: ManifestFacts): String =
    withFacts("<manifest/>", facts)

internal fun withFacts(text: String, facts: ManifestFacts): String {
    val factory = DocumentBuilderFactory.newInstance()
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    val document = factory.newDocumentBuilder().parse(InputSource(StringReader(text)))
    val manifest = document.documentElement
    require(manifest.tagName == "manifest") { "not a manifest" }
    manifest.setAttribute("xmlns:android", ANDROID)
    manifest.setAttribute("package", facts.packageName)
    generateSequence(manifest.firstChild) { it.nextSibling }
        .filterIsInstance<Element>()
        .filter { it.tagName == USES_SDK }
        .toList()
        .forEach { manifest.removeChild(it) }
    val levels = document.createElement(USES_SDK)
    levels.setAttribute("android:minSdkVersion", facts.minSdk)
    levels.setAttribute("android:targetSdkVersion", facts.targetSdk)
    manifest.insertBefore(levels, manifest.firstChild)
    val transformer = TransformerFactory.newInstance().newTransformer()
    transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes")
    return StringWriter().also { transformer.transform(DOMSource(document), StreamResult(it)) }.toString() + "\n"
}

private const val ANDROID = "http://schemas.android.com/apk/res/android"
private const val USES_SDK = "uses-sdk"
