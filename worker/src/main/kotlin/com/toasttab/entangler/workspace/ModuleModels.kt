package com.toasttab.entangler.workspace

import com.toasttab.entangler.Fresh
import com.toasttab.entangler.sha256
import org.w3c.dom.Element
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries

internal class ManifestFacts(
    val packageName: String,
    val minSdk: String,
    val targetSdk: String,
    val merged: Path?
)

internal class LintOptions(
    val disabled: List<String>,
    val warningsAsErrors: Boolean,
    val severities: Map<String, String>
)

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

internal class ModuleModels(
    private val freshMillis: Long,
    private val refresher: Executor,
    private val wiring: (Worktree) -> Wiring
) {
    private sealed interface Library

    private class Jars(
        val paths: List<Path>
    ) : Library

    private class Dependency(
        val module: String
    ) : Library

    private class Model(
        val stamp: String,
        val root: Path,
        val directory: Path,
        val test: Boolean,
        val android: Boolean,
        val boot: List<Path>,
        val libraries: List<Library>,
        val outputs: List<String>,
        val compileTarget: String,
        val manifest: ManifestFacts?,
        val lint: LintOptions,
    )

    private class Coverage(
        val stamp: Long,
        val variant: String,
        val main: List<String>,
        val test: List<String>,
        val fixtures: List<String>,
        val outputs: List<String>
    ) {
        fun test(sources: String): Boolean? =
            when {
                main.any { it.under(sources) } || fixtures.any { it.under(sources) } -> false
                test.any { it.under(sources) } -> true
                else -> null
            }

        private fun String.under(sources: String): Boolean =
            this == sources || startsWith("$sources/")
    }

    private class Offered(
        val entries: List<Path>,
        val written: Long
    )

    private class Located(
        val root: Path,
        val directory: Path,
        val stamp: String,
        val test: Boolean
    )

    private class Resolved {
        @Volatile
        var model: Model? = null

        @Volatile
        var classpath: ModuleClasspath? = null

        @Volatile
        var checked = 0L
        val checking = AtomicBoolean()
    }

    private val resolved = ConcurrentHashMap<String, Resolved>()
    private val coverages = ConcurrentHashMap<Path, Coverage>()
    private val offers = Fresh<String, Offered>(freshMillis)
    private val declared = ConcurrentHashMap<String, List<Path>>()
    private val markers = ConcurrentHashMap<String, List<Path>>()

    fun find(worktree: Worktree, module: String, sources: String): ModuleClasspath? {
        val key = "${worktree.root}|$module|$sources"
        val known = resolved[key] ?: Resolved().also { look(worktree, module, sources, it) }.also { resolved[key] = it }
        if (System.nanoTime() - known.checked >= freshMillis * 1_000_000 && known.checking.compareAndSet(false, true)) {
            refresher.execute {
                try {
                    look(worktree, module, sources, known)
                } finally {
                    known.checking.set(false)
                }
            }
        }
        return known.classpath
    }

    private fun look(worktree: Worktree, module: String, sources: String, known: Resolved) {
        val place = locate(worktree, module, sources)
        val model = place?.let { known.model?.takeIf { last -> last.stamp == it.stamp } ?: parse(it, module) }
        known.classpath = model?.let { assemble(worktree, module, it, known.classpath) }
        known.model = model
        known.checked = System.nanoTime()
    }

    private fun locate(worktree: Worktree, module: String, sources: String): Located? {
        val models = wiring(worktree).at(module)?.lint?.models ?: return null
        return worktree.buildRoots()
            .flatMap { root -> models.map { root to root.resolve(it) } }
            .mapNotNull { (root, directory) ->
                val covered = coverage(directory) ?: return@mapNotNull null
                covered.test(sources)?.let { Located(root, directory, "$directory:${covered.stamp}", it) }
            }
            .maxByOrNull { if (it.root == worktree.root) Long.MAX_VALUE else it.stamp.substringAfterLast(':').toLong() }
    }

    private fun coverage(directory: Path): Coverage? {
        val stamp = directory.resolve("module.xml").toFile().lastModified()
        if (stamp == 0L) {
            return null
        }
        coverages[directory]?.takeIf { it.stamp == stamp }?.let { return it }
        val libraries = runCatching { directory.listDirectoryEntries("*-artifact-libraries.xml") }.getOrNull()?.firstOrNull() ?: return null
        val variant = libraries.fileName.toString().removeSuffix("-artifact-libraries.xml")
        val element = runCatching { document(directory.resolve("$variant.xml")) }.getOrNull() ?: return null
        val covered =
            Coverage(
                stamp = stamp,
                variant = variant,
                main = element.sources("sourceProviders"),
                test = element.sources("testSourceProviders"),
                fixtures = element.sources("testFixturesSourceProviders"),
                outputs = element.children("artifact").flatMap { it.getAttribute("classOutputs").split(':') }.filter { it.isNotEmpty() },
            )
        coverages[directory] = covered
        return covered
    }

    private fun Element.sources(providers: String): List<String> =
        children(providers).flatMap { it.children("sourceProvider") }.flatMap { it.getAttribute("javaDirectories").split(':') }.filter {
            it.isNotEmpty() &&
                !it.startsWith("/")
        }

    private fun parse(place: Located, module: String): Model? {
        val directory = place.directory
        val covered = coverage(directory) ?: return null
        val variant = covered.variant
        val moduleElement = document(directory.resolve("module.xml"))
        val compileNames = mutableSetOf<String>()
        document(directory.resolve("$variant-artifact-dependencies.xml")).children("compile").forEach { compile ->
            compileNames += compile.getAttribute("roots").split(',').filter { it.isNotEmpty() }
            compile.descendants("dependency").forEach { compileNames += it.getAttribute("name") }
        }
        val options = moduleElement.children("lintOptions").firstOrNull()
        val variantElement = document(directory.resolve("$variant.xml"))
        val android = moduleElement.getAttribute("type") != "JAVA_LIBRARY"
        return Model(
            stamp = place.stamp,
            root = place.root,
            directory = directory,
            test = place.test,
            android = android,
            boot = moduleElement.getAttribute("bootClassPath").split(':').filter { it.isNotEmpty() }.map(Path::of),
            libraries =
            document(directory.resolve("$variant-artifact-libraries.xml")).children("library").filter {
                it.getAttribute("name") in
                    compileNames
            }.mapNotNull { library ->
                val jars = library.getAttribute("jars")
                val project = library.getAttribute("project")
                when {
                    jars.isNotEmpty() -> Jars(jars.split(':').filter { it.isNotEmpty() }.map(Path::of).filter { it.exists() })
                    project.isNotEmpty() -> Dependency(project.trim(':').replace(':', '/'))
                    else -> null
                }
            },
            outputs = covered.outputs,
            compileTarget = moduleElement.getAttribute("compileTarget"),
            manifest =
            if (android) {
                ManifestFacts(
                    packageName = variantElement.getAttribute("package"),
                    minSdk = variantElement.getAttribute("minSdkVersion").substringBefore('.'),
                    targetSdk = variantElement.getAttribute("targetSdkVersion").substringBefore('.'),
                    merged =
                    variantElement.getAttribute("mergedManifest").takeIf {
                        it.isNotEmpty()
                    }?.let { place.root.resolve("$module/$it") }?.takeIf { it.isRegularFile() },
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
        )
    }

    private fun assemble(worktree: Worktree, module: String, model: Model, last: ModuleClasspath?): ModuleClasspath {
        val offered = model.libraries.map { library -> (library as? Dependency)?.let { offer(worktree, model.root, it.module) } }
        val ownRoot = if (classOutputs(worktree, worktree.root, module).isNotEmpty()) worktree.root else model.root
        val base = ownRoot.resolve(module)
        val own = (classOutputs(worktree, ownRoot, module) + model.outputs.map { base.resolve(it) }.filter { it.exists() }).distinct()
        val compiled =
            maxOf(
                compiled("$ownRoot|$module", declaredOutputs(worktree, ownRoot, module)),
                compiled(
                    "$ownRoot|$module|${model.directory}",
                    model.outputs.map {
                        base.resolve(it)
                    }
                )
            )
        val written = offered.fold(compiled) { sum, offer -> 31 * sum + (offer?.written ?: 0) }
        val stamp = "${model.stamp}|$written"
        if (last?.stamp == stamp) {
            return last
        }
        val entries = mutableSetOf<Path>()
        model.libraries.zip(offered).forEach { (library, offer) ->
            entries += (library as? Jars)?.paths ?: offer!!.entries
        }
        entries += own
        return ModuleClasspath(
            module,
            model.test,
            model.android,
            model.boot,
            entries.toList(),
            own,
            model.compileTarget,
            model.manifest,
            model.lint,
            model.directory,
            stamp,
        )
    }

    private fun offer(worktree: Worktree, root: Path, module: String): Offered =
        offers.get("$root|$module") { offered(worktree, root, module) }

    private fun offered(worktree: Worktree, root: Path, module: String): Offered {
        val compiled = compiled("$root|$module", declaredOutputs(worktree, root, module))
        for (names in wiring(worktree).at(module)?.offers.orEmpty()) {
            val jars = names.map(root::resolve)
            val written = jars.map { it.toFile().lastModified() }
            if (written.first() == 0L) {
                continue
            }
            if (written.first() < compiled) {
                break
            }
            return Offered(jars.filterIndexed { index, _ -> written[index] != 0L }, written.fold(0L) { sum, at -> 31 * sum + at })
        }
        return Offered(classOutputs(worktree, root, module), compiled)
    }

    private fun compiled(key: String, directories: List<Path>): Long {
        val known =
            markers[key] ?: directories
                .map { it.resolve("META-INF") }
                .filter { it.isDirectory() }
                .flatMap { directory -> runCatching { directory.listDirectoryEntries("*.kotlin_module") }.getOrDefault(emptyList()) }
                .also {
                    if (it.isNotEmpty()) {
                        markers[key] = it
                    }
                }
        return known.maxOfOrNull { it.toFile().lastModified() } ?: 0
    }

    private fun classOutputs(worktree: Worktree, root: Path, module: String): List<Path> =
        declaredOutputs(worktree, root, module).filter { it.exists() }

    private fun declaredOutputs(worktree: Worktree, root: Path, module: String): List<Path> {
        val key = "$root|$module"
        declared[key]?.let { return it }
        val project = wiring(worktree).at(module)
        val main =
            project?.lint?.models.orEmpty().firstNotNullOfOrNull { location ->
                coverage(root.resolve(location))?.takeIf { it.main.isNotEmpty() }
            }
                ?: return (project?.classes?.ifEmpty { project.offers.firstOrNull().orEmpty() }).orEmpty().map(root::resolve)
        val base = root.resolve(module)
        return main.outputs.map { base.resolve(it) }.also { declared[key] = it }
    }

    private fun document(file: Path): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file.toFile()).documentElement

    private fun Element.children(name: String): List<Element> =
        generateSequence(firstChild) { it.nextSibling }.filterIsInstance<Element>().filter { it.tagName == name }.toList()

    private fun Element.descendants(name: String): List<Element> {
        val nodes = getElementsByTagName(name)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }
}
