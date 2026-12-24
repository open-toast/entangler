package com.toasttab.entangler.workspace

import com.toasttab.entangler.FRESH_MILLIS
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.sha256
import org.w3c.dom.Element
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries

internal class ManifestFacts(val packageName: String, val minSdk: String, val targetSdk: String, val merged: Path?)

internal class LintOptions(val disabled: List<String>, val warningsAsErrors: Boolean, val severities: Map<String, String>)

internal class ModuleClasspath(
    val module: String,
    val test: Boolean,
    val android: Boolean,
    val boot: List<Path>,
    val entries: List<Path>,
    val friends: List<Path>,
    val compileTarget: String,
    val manifest: ManifestFacts?,
    val lint: LintOptions,
    val origin: Path,
    val stamp: String,
) {
    /** A hash of all inputs to the compiler session for this classpath. Worktrees that share build outputs have the same hash. */
    val identity: String = sha256(listOf(stamp, module, test, android, compileTarget, boot, entries, friends).joinToString("|"))
}

internal class ModuleModels {
    private class Parsed(val stamp: String, val classpath: ModuleClasspath)

    private class Located(val root: Path, val directory: Path, val stamp: String)

    private val cache = ConcurrentHashMap<String, Parsed>()
    private val located = Fresh<String, Located?>(FRESH_MILLIS)
    private val outputs = ConcurrentHashMap<String, List<Path>>()

    fun find(worktree: Worktree, module: String, test: Boolean): ModuleClasspath? {
        val key = "${worktree.root}|$module|$test"
        val model = located.get(key) { locate(worktree, module, test) } ?: return null
        cache[key]?.takeIf { it.stamp == model.stamp }?.let { return it.classpath }
        val classpath = parse(worktree, model.root, module, model.directory, test, model.stamp) ?: return null
        cache[key] = Parsed(model.stamp, classpath)
        return classpath
    }

    private fun locate(worktree: Worktree, module: String, test: Boolean): Located? {
        val models = worktree.profile.models
        val candidates = if (test) models.test else models.main
        val (root, directory) =
            worktree.buildRoots()
                .flatMap { root -> candidates.map { root to root.resolve("$module/$it") } }
                .filter { it.second.resolve("module.xml").isRegularFile() }
                .maxByOrNull { (root, directory) -> (if (root == worktree.root) Long.MAX_VALUE else Files.getLastModifiedTime(directory.resolve("module.xml")).toMillis()) }
                ?: return null
        return Located(root, directory, "${directory}:${Files.getLastModifiedTime(directory.resolve("module.xml")).toMillis()}")
    }

    private fun parse(worktree: Worktree, root: Path, module: String, directory: Path, test: Boolean, stamp: String): ModuleClasspath? {
        val libraries = directory.listDirectoryEntries("*-artifact-libraries.xml").firstOrNull() ?: return null
        val variant = libraries.fileName.toString().removeSuffix("-artifact-libraries.xml")
        val moduleElement = document(directory.resolve("module.xml"))
        val compileNames = HashSet<String>()
        document(directory.resolve("$variant-artifact-dependencies.xml")).children("compile").forEach { compile ->
            compileNames += compile.getAttribute("roots").split(',').filter { it.isNotEmpty() }
            compile.descendants("dependency").forEach { compileNames += it.getAttribute("name") }
        }
        val entries = LinkedHashSet<Path>()
        for (library in document(libraries).children("library")) {
            if (library.getAttribute("name") !in compileNames) {
                continue
            }
            val jars = library.getAttribute("jars")
            val project = library.getAttribute("project")
            if (jars.isNotEmpty()) {
                jars.split(':').filter { it.isNotEmpty() }.mapTo(entries, Path::of)
            } else if (project.isNotEmpty()) {
                entries += classOutputs(worktree, root, project.trim(':').replace(':', '/'))
            }
        }
        val own = classOutputs(worktree, worktree.root, module).ifEmpty { classOutputs(worktree, root, module) }
        entries += own
        val options = moduleElement.children("lintOptions").firstOrNull()
        val variantElement = document(directory.resolve("$variant.xml"))
        val android = moduleElement.getAttribute("type") != "JAVA_LIBRARY"
        return ModuleClasspath(
            module = module,
            test = test,
            android = android,
            boot = moduleElement.getAttribute("bootClassPath").split(':').filter { it.isNotEmpty() }.map(Path::of),
            entries = entries.filter { it.exists() },
            friends = own,
            compileTarget = moduleElement.getAttribute("compileTarget"),
            manifest =
                if (android) {
                    ManifestFacts(
                        packageName = variantElement.getAttribute("package"),
                        minSdk = variantElement.getAttribute("minSdkVersion").substringBefore('.'),
                        targetSdk = variantElement.getAttribute("targetSdkVersion").substringBefore('.'),
                        merged = variantElement.getAttribute("mergedManifest").takeIf { it.isNotEmpty() }?.let { root.resolve("$module/$it") }?.takeIf { it.isRegularFile() },
                    )
                } else {
                    null
                },
            lint =
                LintOptions(
                    disabled = options?.getAttribute("disable").orEmpty().split(',').filter { it.isNotEmpty() },
                    warningsAsErrors = options?.getAttribute("warningsAsErrors") == "true",
                    severities = options?.descendants("severity").orEmpty().associate { it.getAttribute("id") to it.getAttribute("severity") },
                ),
            origin = directory,
            stamp = stamp,
        )
    }

    private fun classOutputs(worktree: Worktree, root: Path, module: String): List<Path> =
        outputs.computeIfAbsent("$root|$module") {
            val base = root.resolve(module)
            val model = worktree.profile.models.main.map { base.resolve(it) }.firstOrNull { it.resolve("module.xml").isRegularFile() }
            val declared =
                model?.listDirectoryEntries("*-artifact-libraries.xml")?.firstOrNull()?.let { libraries ->
                    val variant = libraries.fileName.toString().removeSuffix("-artifact-libraries.xml")
                    document(model.resolve("$variant.xml")).children("artifact").flatMap { artifact ->
                        artifact.getAttribute("classOutputs").split(':').filter { it.isNotEmpty() }.map { base.resolve(it) }
                    }
                }
            (declared ?: worktree.profile.models.fallbackClasses.map { base.resolve(it) }).filter { it.exists() && (it.isRegularFile() || it.isDirectory()) }
        }

    private fun document(file: Path): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file.toFile()).documentElement

    private fun Element.children(name: String): List<Element> {
        val result = ArrayList<Element>()
        var node = firstChild
        while (node != null) {
            if (node is Element && node.tagName == name) {
                result += node
            }
            node = node.nextSibling
        }
        return result
    }

    private fun Element.descendants(name: String): List<Element> {
        val nodes = getElementsByTagName(name)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }
}
