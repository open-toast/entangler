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

package com.toasttab.entangler.workspace

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.Refreshed
import com.toasttab.entangler.Span
import com.toasttab.entangler.UNUSED
import com.toasttab.entangler.analyzer.api.Built
import com.toasttab.entangler.analyzer.api.ClassListing
import com.toasttab.entangler.analyzer.api.Held
import com.toasttab.entangler.analyzer.api.KOTLIN
import com.toasttab.entangler.analyzer.api.LintOptions
import com.toasttab.entangler.analyzer.api.ListedEntry
import com.toasttab.entangler.analyzer.api.MAIN_MANIFEST
import com.toasttab.entangler.analyzer.api.MAIN_SOURCES
import com.toasttab.entangler.analyzer.api.ManifestFacts
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.ResourceClass
import com.toasttab.entangler.analyzer.api.SourceFacts
import com.toasttab.entangler.analyzer.api.SourceKind
import com.toasttab.entangler.analyzer.api.TestFolders
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.madeFrom
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.children
import com.toasttab.entangler.descendants
import com.toasttab.entangler.parseXml
import org.w3c.dom.Element
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

internal class ModuleModels(
    fresh: Duration,
    private val refresher: Executor,
    now: () -> Duration,
    private val clock: InstantSource,
    private val preferred: (Worktree) -> List<String>,
    private val wiring: (Worktree) -> Wiring
) {
    private sealed interface Library

    private class Jars(
        val paths: List<Path>,
        val key: String,
        val local: Local?,
        missing: Boolean
    ) : Library {
        val gone = local.takeIf { missing }
    }

    private class Local(
        val module: String,
        val variant: String?,
        val fixtures: Boolean
    )

    private class Stood(
        val entries: List<Path>,
        val written: Long,
        val stale: List<Path>,
        val unbuilt: Unbuilt?,
        val built: Built?,
    )

    private class Had(
        val module: String,
        val variant: String,
        val fixtures: Boolean,
        val timed: Built?,
        val entries: List<Path>,
    ) {
        constructor(module: String, variant: String, fixtures: Boolean, stood: Stood) :
            this(module, variant, fixtures, stood.built, if (stood.unbuilt == null) stood.entries else emptyList())
    }

    private class Lent(
        val entries: List<Path>,
        val written: Long,
        val root: Path,
        val compiled: Long,
    )

    private enum class Classes(
        val label: String,
        val android: String,
        val jvm: String
    ) {
        MAIN("classes", "", ""),
        FIXTURES("test fixtures", FIXTURES_SUFFIX, FIXTURES_SUFFIX),
        TESTS("unit tests", UNIT_TEST, "Test")
    }

    private class Dependency(
        val module: String
    ) : Library

    private class Model(
        val place: Located,
        val name: String,
        val proof: String?,
        val android: Boolean,
        val library: Boolean,
        val boot: List<Path>,
        val libraries: List<Library>,
        val checks: List<Path>,
        val compileTarget: String,
        val manifest: ManifestFacts?,
        val lint: LintOptions,
        val annotations: List<Path>,
        val desugaring: String?,
        val backported: List<Path>,
    )

    private class Coverage(
        val stamp: Long,
        val variant: String,
        val main: List<String>,
        val test: List<String>,
        val unit: List<String>,
        val instrumented: List<String>,
        val fixtures: List<String>,
        val outputs: List<String>,
        val manifests: List<String>,
        val resources: List<String>,
        val generated: List<String>,
        val proof: String?,
    ) {
        fun kind(sources: String): SourceKind? =
            when {
                main.any { it.under(sources) } -> SourceKind.MAIN
                fixtures.any { it.under(sources) } -> SourceKind.TEST_FIXTURES
                instrumented.any { it.under(sources) } -> SourceKind.INSTRUMENTATION_TESTS
                unit.any { it.under(sources) } -> SourceKind.UNIT_TESTS
                test.any { it.under(sources) } -> SourceKind.UNKNOWN_TEST
                else -> null
            }

        private fun String.under(sources: String): Boolean =
            this == sources || startsWith("$sources/")
    }

    private class Offered(
        val entries: List<Path>,
        val written: Long,
        val compiled: Long,
        val oldest: Long,
    )

    private class Located(
        val root: Path,
        val directory: Path,
        val coverage: Coverage,
        val kind: SourceKind
    ) {
        val test = kind.tests
    }

    private class Facts(
        val stamp: String,
        val changed: Instant
    )

    private class Beyond(
        val directory: String,
        val libraries: List<String>
    )

    private class Marked(
        val files: List<Path>,
        val written: List<Long>
    )

    private data class Sources(
        val worktree: Worktree,
        val module: String,
        val directory: String,
        val variant: String?,
        val task: String? = null,
    )

    private class Resolved(
        val model: Model?,
        val classpath: ModuleClasspath?,
        val wiring: Wiring
    )

    private val resolved = Refreshed<Sources, Resolved>(fresh, UNUSED, refresher, now, ::look)
    private val asked =
        Caffeine.newBuilder().expireAfterWrite(UNUSED).ticker { now().toNanos() }.executor(Runnable::run).build<Sources, Boolean>()
    private val told =
        Caffeine.newBuilder().expireAfterAccess(UNUSED).ticker { now().toNanos() }.executor(Runnable::run).build<Worktree, Wiring>()
    private val coverages = Caffeine.newBuilder().expireAfterAccess(UNUSED).build<Path, Coverage>()
    private val offers = Fresh<String, Offered>(fresh)
    private val listings = Fresh<List<Path>, Pair<Long, Long>>(Duration.ZERO)
    private val directories = Fresh<Path, ListedEntry>(Duration.ZERO)
    private val counts = ConcurrentHashMap<String, MutableSet<String>>()
    private val markers = Caffeine.newBuilder().expireAfterAccess(UNUSED).build<String, Marked>()

    fun find(worktree: Worktree, module: String, sources: String): ModuleClasspath? =
        find(worktree, module, sources, null)

    private fun find(worktree: Worktree, module: String, sources: String, variant: String?): ModuleClasspath? =
        seen(Sources(worktree, module, sources, variant)).classpath

    fun counted(): String? {
        val sets = counts.remove(HELD)?.size ?: return null
        val untimed = counts.remove(UNTIMED)?.size ?: 0
        val unread = counts.remove(UNREAD)?.size ?: 0
        return "classpaths read since the sync before hold the classes of $sets source sets: nothing says when those of $untimed " +
            "were compiled, and no sync read what those of $unread are compiled from"
    }

    private fun count(what: String, root: Path, sets: Collection<Pair<String, Boolean>>) {
        if (sets.isNotEmpty()) {
            counts.computeIfAbsent(what) { ConcurrentHashMap.newKeySet() } += sets.map { (dir, fixtures) -> "$root|$dir|$fixtures" }
        }
    }

    fun compiled(worktree: Worktree, module: String, task: String): ModuleClasspath? =
        seen(Sources(worktree, module, "", null, task)).classpath

    fun reread(worktree: Worktree, module: String, sources: String, task: String?) {
        (listOf(null) + preferred(worktree)).forEach { resolved.again(Sources(worktree, module, sources, it)) }
        if (task != null) {
            resolved.again(Sources(worktree, module, "", null, task))
        }
    }

    private fun seen(sources: Sources): Resolved {
        asked.put(sources, true)
        val wired = wiring(sources.worktree)
        val known = resolved.get(sources)
        return when {
            known.wiring !== wired -> resolved.renewed(sources) { it.wiring !== wired }.takeIf { it.wiring === wired } ?: resolved.again(sources)
            known.classpath == null -> resolved.again(sources)
            known.model?.let(::rewritten) == true -> resolved.again(sources, known)
            else -> known
        }
    }

    private fun rewritten(model: Model): Boolean =
        model.proof == null || facts(model.place.directory, model.place.coverage.variant)?.stamp != model.proof

    private fun proof(directory: Path, variant: String, began: Instant): String? =
        facts(directory, variant)?.takeIf { it.changed.plus(SETTLED).isBefore(began) }?.stamp

    private fun facts(directory: Path, variant: String): Facts? =
        runCatching {
            val read = modelFiles(variant).map { Files.readAttributes(directory.resolve(it), FACTS) }
            val changed = read.map { it.getValue("ctime") as FileTime }
            val stamp =
                read.indices.joinToString("|") { at ->
                    val modified = read[at].getValue("lastModifiedTime") as FileTime
                    val times = listOf(modified, changed[at]).map { it.to(TimeUnit.NANOSECONDS) }
                    (listOf(read[at]["dev"], read[at]["ino"], read[at]["size"]) + times).joinToString(":")
                }
            Facts(stamp, changed.max().toInstant())
        }
            .getOrNull()

    fun synced(worktree: Worktree) {
        val sharing = asked.asMap().keys.mapTo(mutableSetOf()) { it.worktree }.filter { it.repo.main == worktree.repo.main }
        if (sharing.isEmpty()) {
            return
        }
        refresher.execute {
            sharing.forEach { shared ->
                try {
                    val wired = wiring(shared)
                    turned(shared, wired)?.let { renew(it, wired) }
                } catch (_: Exception) {
                }
            }
        }
    }

    fun wired(worktree: Worktree, wiring: Wiring) {
        val used = turned(worktree, wiring) ?: return
        refresher.execute { renew(used, wiring) }
    }

    private fun turned(worktree: Worktree, wiring: Wiring): List<Sources>? {
        if (told.getIfPresent(worktree) === wiring) {
            return null
        }
        if (told.asMap().put(worktree, wiring) === wiring) {
            return null
        }
        val used =
            asked.asMap().keys.filter { sources ->
                sources.worktree == worktree &&
                    resolved.kept(sources)?.let { it.wiring !== wiring } == true
            }
        return used.takeIf { it.isNotEmpty() }
    }

    private fun renew(used: List<Sources>, wired: Wiring) {
        val renew = {
            used.forEach { sources ->
                try {
                    resolved.renewed(sources) { it.wiring !== wired }
                } catch (_: Exception) {
                }
            }
        }
        if (Span.current() == null) {
            Span().use { it.during(renew) }
        } else {
            renew()
        }
    }

    fun asked(worktree: Worktree, module: String, sources: String): List<ModuleClasspath> =
        preferred(worktree).mapNotNull { find(worktree, module, sources, it) }.distinctBy { it.origin }

    fun of(worktree: Worktree, module: String, sources: String, variant: String): ModuleClasspath? {
        val kind = KINDS[sources] ?: return null
        val found = seen(Sources(worktree, module, sources, null))
        val model = found.model ?: return null
        val usual = found.classpath?.takeIf { it.modeled && it.test == (kind == TEST_KIND) } ?: return null
        val apart = found.wiring.at(module)?.compile?.apart?.takeIf { it.from.equals(usual.variant, ignoreCase = true) } ?: return null
        val difference = apart.kinds[kind]?.entries?.firstOrNull { it.key.equals(variant, ignoreCase = true) }?.value ?: return null
        val lacked = difference.lacks.toSet()
        val removed = difference.lacks.mapNotNullTo(mutableSetOf(), ::jar)
        model.libraries.forEach { library ->
            when (library) {
                is Jars ->
                    if (library.key in lacked) {
                        removed += library.paths
                    }

                is Dependency ->
                    if ("$PROJECT:${library.module.replace('/', ':')}" in lacked) {
                        removed += offer(worktree, model.place.root, library.module).entries
                    }
            }
        }
        difference.lacks.mapNotNull(::directory).forEach { removed += offer(worktree, worktree.root, it).entries }
        val jars = difference.has.mapNotNull(::jar)
        if (!jars.all { it.exists() }) {
            return null
        }
        val gained = difference.has.mapNotNull(::directory).flatMap { offer(worktree, worktree.root, it).entries } + jars
        val listed = listing(gained - usual.entries.toSet(), worktree.root, emptyList(), emptyList())
        return usual.of(variant, (gained + usual.entries.filter { it !in removed }).distinct(), listed)
    }

    private fun jar(reported: String): Path? =
        reported.takeIf { it.startsWith('/') }?.let(Path::of)

    private fun directory(reported: String): String? =
        reported.takeIf { it.startsWith(PROJECT) }?.removePrefix(PROJECT)?.trim(':')?.replace(':', '/')

    private fun listing(entries: List<Path>, root: Path, built: List<Built>, generated: List<ResourceClass>): ClassListing {
        val written = built.flatMapTo(mutableSetOf()) { set -> set.held.map { it.path } } + generated.map { it.jar }
        val listed = entries.filter { !it.name.endsWith(JAR) || it.startsWith(root) || it in written }
        val span = Span.current() ?: return ClassListing.of(listed, clock.instant())
        return ClassListing.of(listed) { entry ->
            directories.within(span, entry) {
                if (!it.name.endsWith(JAR)) {
                    span.count(LISTED)
                }
                ListedEntry.of(it, clock.instant())
            }
        }
    }

    private fun look(sources: Sources, known: Resolved?): Resolved {
        Span.current()?.count(LOOKED)
        val wired = wiring(sources.worktree)
        val project = wired.at(sources.module)
        if (sources.task != null) {
            return Resolved(null, given(sources.worktree, project, sources.module, sources.task, known?.classpath), wired)
        }
        val covering = locate(sources, project, sources.directory)
        val beyond = if (covering == null) beyond(sources, project) else null
        val place = covering ?: beyond?.let { locate(sources.copy(variant = suited(sources, project)), project, MAIN_SOURCES) }
        val model =
            place?.let {
                known?.model?.takeIf { last -> last.place.directory == it.directory && !rewritten(last) } ?: parse(it, sources.module, project)
            }
        return Resolved(model, model?.let { assemble(sources.worktree, project, sources.module, it, known?.classpath, beyond) }, wired)
    }

    private fun suited(sources: Sources, project: ProjectWiring?): String? {
        val named = sources.directory.removePrefix("src/").replaceFirstChar(Char::uppercase)
        val compiled =
            project?.compiles.orEmpty().mapNotNull { task ->
                COMPILERS.firstNotNullOfOrNull { compiler ->
                    task.removePrefix("compile").takeIf { it.endsWith(named + compiler) }?.removeSuffix(named + compiler)
                }
            }
        val variants = compiled.filter { it.isNotEmpty() }.map { it.replaceFirstChar(Char::lowercase) }
        return sources.variant?.takeIf { it in variants } ?: variants.firstOrNull() ?: sources.variant
    }

    private fun beyond(sources: Sources, project: ProjectWiring?): Beyond? {
        val name = sources.directory.removePrefix("src/")
        val libraries = project?.compile?.libraries.orEmpty()
        return libraries.entries
            .firstOrNull { (kind, _) ->
                kind !in MODELED && name.startsWith(kind)
            }
            ?.let { Beyond(sources.directory, it.value) }
    }

    private fun locate(sources: Sources, project: ProjectWiring?, directory: String): Located? {
        val worktree = sources.worktree
        val written = project?.compile?.models ?: return null
        val asked = written.filter { location -> sources.variant?.let { location.contains(it, ignoreCase = true) } == true }
        val others = written - asked.toSet()

        fun under(root: Path, locations: List<String>): List<Located> =
            locations.mapNotNull { location ->
                val place = root.resolve(location)
                coverage(place)?.let { covered -> covered.kind(directory)?.let { Located(root, place, covered, it) } }
            }
        val elsewhere = worktree.buildRoots().drop(1)
        val found =
            sequence {
                yieldAll(under(worktree.root, asked).take(1))
                yieldAll(elsewhere.flatMap { under(it, asked) }.sortedByDescending { it.coverage.stamp })
                yieldAll(under(worktree.root, others).take(1))
                yieldAll(elsewhere.flatMap { under(it, others) }.sortedByDescending { it.coverage.stamp })
            }
        return found.firstOrNull(::whole) ?: found.firstOrNull()
    }

    private fun whole(place: Located): Boolean =
        runCatching {
            val variant = place.coverage.variant
            val described = parseXml(place.directory.resolve("$variant-artifact-libraries.xml")).children("library")
            val compiled = compileNames(parseXml(place.directory.resolve("$variant-artifact-dependencies.xml")))
            described
                .filter { it.getAttribute("name") in compiled && !it.getAttribute("name").startsWith(LOCAL) }
                .all { library -> library.files("jars").all { Path.of(it).exists() } }
        }
            .getOrDefault(false)

    private fun compileNames(dependencies: Element): Set<String> {
        val names = mutableSetOf<String>()
        dependencies.children("compile").forEach { compile ->
            names += compile.getAttribute("roots").split(',').filter { it.isNotEmpty() }
            compile.descendants("dependency").forEach { names += it.getAttribute("name") }
        }
        return names
    }

    private fun coverage(directory: Path): Coverage? {
        val stamp = directory.resolve(MODEL_MARKER).toFile().lastModified()
        if (stamp == 0L) {
            return null
        }
        coverages.getIfPresent(directory)?.takeIf { it.proof != null && facts(directory, it.variant)?.stamp == it.proof }?.let { return it }
        val began = clock.instant()
        val libraries = runCatching { directory.listDirectoryEntries("*-artifact-libraries.xml") }.getOrNull()?.firstOrNull() ?: return null
        val variant = libraries.fileName.toString().removeSuffix("-artifact-libraries.xml")
        val element = runCatching { parseXml(directory.resolve("$variant.xml")) }.getOrNull() ?: return null
        val covered =
            Coverage(
                stamp = stamp,
                variant = variant,
                main = element.sources("sourceProviders"),
                test = element.sources("testSourceProviders"),
                unit = element.sources("testSourceProviders") { it.getAttribute("unitTest") == "true" },
                instrumented = element.sources("testSourceProviders") { it.getAttribute("androidTest") == "true" },
                fixtures = element.sources("testFixturesSourceProviders"),
                outputs = element.children("artifact").flatMap { it.files("classOutputs") },
                manifests = element.listed("sourceProviders", "manifests"),
                resources = element.children("sourceProviders").flatMap { it.children("sourceProvider") }.flatMap { it.files("resDirectories") },
                generated = element.children("artifact").flatMap { it.files("generatedResourceFolders") },
                proof = proof(directory, variant, began),
            )
        coverages.put(directory, covered)
        return covered
    }

    private fun Element.sources(providers: String, among: (Element) -> Boolean = { true }): List<String> =
        listed(providers, "javaDirectories", among)

    private fun Element.listed(providers: String, attribute: String, among: (Element) -> Boolean = { true }): List<String> =
        children(providers).flatMap { it.children("sourceProvider") }.filter(among).flatMap { it.files(attribute) }.filter {
            !it.startsWith("/")
        }

    private fun Element.files(name: String): List<String> =
        getAttribute(name).split(':').filter { it.isNotEmpty() }

    private fun parse(place: Located, module: String, project: ProjectWiring?): Model {
        val directory = place.directory
        val variant = place.coverage.variant
        val began = clock.instant()
        val read = modelFiles(variant).map { Files.readAllBytes(directory.resolve(it)) }
        val (moduleElement, variantElement, librariesElement, dependencies) = read.map(::parseXml)
        val compileNames = compileNames(dependencies)
        val options = moduleElement.children("lintOptions").firstOrNull()
        val type = moduleElement.getAttribute("type")
        val android = type != "JAVA_LIBRARY"
        val described = librariesElement.children("library")
        val compiled = described.filter { it.getAttribute("name") in compileNames }
        val artifact = variantElement.children("artifact").firstOrNull()
        val desugars = variantElement.children("buildFeatures").any { it.getAttribute("coreLibraryDesugaring") == "true" }
        val ownList = place.kind != SourceKind.UNIT_TESTS && place.kind != SourceKind.UNKNOWN_TEST
        val listed = if (ownList) artifact?.files("desugaredMethodsFiles").orEmpty() else emptyList()
        return Model(
            place = place,
            name = sha256(read.joinToString("|", transform = ::sha256)),
            proof = proof(directory, variant, began),
            android = android,
            library = type in LIBRARIES,
            boot = moduleElement.files("bootClassPath").map(Path::of),
            libraries =
            compiled.mapNotNull { library ->
                val jars = library.getAttribute("jars")
                val named = library.getAttribute("name")
                val depended = library.getAttribute("project")
                when {
                    jars.isNotEmpty() -> {
                        val listed = library.files("jars").map(Path::of)
                        val there = listed.filter { it.exists() }
                        Jars(there, keyOf(named), localOf(named), there.size < listed.size)
                    }

                    depended.isNotEmpty() ->
                        localOf(named)?.takeIf { it.fixtures }?.let { Jars(emptyList(), keyOf(named), it, true) }
                            ?: Dependency(depended.trim(':').replace(':', '/'))

                    else -> null
                }
            },
            checks =
            described
                .mapNotNull { library ->
                    val folder = library.getAttribute("folder")
                    val jar = library.getAttribute("lintJar")
                    if (folder.isEmpty() || jar.isEmpty()) null else Path.of(folder).resolve(jar).takeIf { it.exists() }
                }
                .distinct(),
            compileTarget = moduleElement.getAttribute("compileTarget"),
            manifest =
            if (android) {
                ManifestFacts(
                    packageName = variantElement.getAttribute("package"),
                    minSdk = variantElement.getAttribute("minSdkVersion").substringBefore('.'),
                    targetSdk = variantElement.getAttribute("targetSdkVersion").substringBefore('.'),
                    merged = variantElement.getAttribute("mergedManifest").takeIf { it.isNotEmpty() }?.let { place.root.resolve("$module/$it") },
                    root = place.root,
                    sources = (mainCoverage(place.root, project) ?: place.coverage).manifests.ifEmpty { listOf(MAIN_MANIFEST) },
                )
            } else {
                null
            },
            lint =
            LintOptions(
                disabled = options?.getAttribute("disable").orEmpty().split(',').filter { it.isNotEmpty() },
                warningsAsErrors = options?.getAttribute("warningsAsErrors") == "true",
                checkTestSources = options?.getAttribute("checkTestSources") == "true",
                severities = options?.descendants("severity").orEmpty().associate { it.getAttribute("id") to it.getAttribute("severity") },
                ignoreTestSources = options?.getAttribute("ignoreTestSources") == "true",
                ignoreTestFixtures = options?.getAttribute("ignoreTestFixturesSources") == "true",
            ),
            annotations =
            compiled
                .mapNotNull { library ->
                    val folder = library.getAttribute("folder")
                    val archive = library.getAttribute("externalAnnotations")
                    if (folder.isEmpty() || archive.isEmpty() || library.getAttribute("project").isNotEmpty()) {
                        null
                    } else {
                        Path.of(folder).resolve(archive).takeIf { it.exists() }
                    }
                }
                .distinct(),
            desugaring = DESUGARS_LIBRARY.takeIf { desugars },
            backported =
            if (desugars) {
                listed.ifEmpty { variantElement.files("desugaredMethodsFiles") }.map(Path::of).filter { it.exists() }
            } else {
                emptyList()
            },
        )
    }

    private fun assemble(
        worktree: Worktree,
        project: ProjectWiring?,
        module: String,
        model: Model,
        last: ModuleClasspath?,
        beyond: Beyond?,
    ): ModuleClasspath {
        val place = model.place
        val offered = model.libraries.map { library -> (library as? Dependency)?.let { offer(worktree, place.root, it.module) } }
        val variant = place.coverage.variant
        val stood =
            model.libraries
                .filterIsInstance<Jars>()
                .mapNotNull { library ->
                    library.gone?.takeIf { it.fixtures || it.module != module }?.let { library to stand(worktree, place.root, it, variant) }
                }
                .toMap()
        val here = classOutputs(worktree, worktree.root, module)
        val compiling = here.isEmpty() && declaredOutputs(worktree, worktree.root, module).any { it.exists() }
        val ownRoot = if (here.isNotEmpty() || compiling) worktree.root else place.root
        val outputs = place.coverage.outputs.map(ownRoot.resolve(module)::resolve)
        val mainClasses = here.ifEmpty { classOutputs(worktree, ownRoot, module) }
        val suite = beyond?.directory?.removePrefix("src/")?.let { variant + it.replaceFirstChar(Char::uppercase) }
        val testClasses =
            when {
                suite != null -> suiteOutputs(outputs, variant, suite)
                place.test -> testOutputs(mainClasses, variant)
                else -> emptyList()
            }
        val own = (mainClasses + outputs.filter { it.exists() } + testClasses).distinct()
        val self = if (beyond == null && place.kind != SourceKind.MAIN) outputs.filter { it.exists() } + testClasses else testClasses
        val builds =
            listOf(
                compiled("$ownRoot|$module", declaredOutputs(worktree, ownRoot, module)),
                compiled("$ownRoot|$module|${place.directory}", outputs),
                compiled("$ownRoot|$module|tests", testClasses)
            )
        val compiled = if (testClasses.isEmpty()) builds.max() else builds.filter { it > 0 }.minOrNull() ?: 0
        val written = offered.fold(compiled) { sum, offer -> 31 * sum + (offer?.written ?: 0) }
        val libraries = project?.compile?.libraries.orEmpty()
        val kinds = listOfNotNull("main", "test".takeIf { place.test }, JVM_FIXTURES.takeIf { place.kind == SourceKind.TEST_FIXTURES })
        val synced = beyond?.libraries.orEmpty() + kinds.flatMap { libraries[it].orEmpty() }
        val (fixtures, others) = synced.partition { it.startsWith(FIXTURES) }
        val (projects, files) = others.partition { it.startsWith(PROJECT) }
        val (shipped, jars) = files.partition { it.startsWith(LINT_CHECKS) }
        val checks = (model.checks + shipped.map { Path.of(it.removePrefix(LINT_CHECKS)) }.filter { it.exists() }).distinct()
        val known = model.libraries.filterIsInstance<Dependency>().mapTo(mutableSetOf()) { it.module }
        known += stood.keys.mapNotNull { library -> library.gone?.takeIf { !it.fixtures }?.module }
        val added = projects.mapNotNull(::directory).filter { it !in known && it != module }.distinct()
        val modeled = model.libraries.filterIsInstance<Jars>().mapNotNull { library -> library.local?.takeIf { it.fixtures }?.module }
        val lenders =
            fixtures
                .map { it.removePrefix(FIXTURES).trim(':').replace(':', '/') }
                .filter { if (it == module) beyond != null else it !in modeled }
                .distinct()
        val lending = lenders.map { stand(worktree, place.root, Local(it, variant.takeIf { _ -> varies(worktree, it) }, true), variant) }
        val lent = lending.flatMap { it.entries }
        val joined = added.map { stand(worktree, worktree.root, Local(it, null, false), variant) }
        val newer = joined.flatMap { it.entries } + lent + jars.map(Path::of).filter { it.exists() }
        val borrowed = lent.maxOfOrNull { it.toFile().lastModified() } ?: 0
        val covered = mainCoverage(place.root, project)
        val main = covered?.main
        val shared = if (place.test && beyond == null) fixtureModels(worktree, module).flatMap { it.fixtures } else emptyList()
        val tests = if (place.test) place.coverage.test + place.coverage.fixtures + shared else emptyList()
        val declared = suite?.let { sourced(worktree, project, module, it) }
        val suited = declared ?: beyond?.let { roots(worktree, module, it.directory) }.orEmpty()
        val assumed =
            beyond?.takeIf { declared == null }?.let {
                "The sources of $module/${it.directory} are taken to be in its java and kotlin directories: the build was synced before " +
                    "a sync read where a source set keeps them."
            }
        val visible = (main.orEmpty() + place.coverage.main + tests + suited).distinct()
        val kind = if (beyond == null) place.kind else SourceKind.UNIT_TESTS
        val held =
            when {
                suite != null -> uncompiled(worktree, module, suite, beyond.directory)
                kind == SourceKind.UNIT_TESTS -> unbuilt(worktree, module, variant, Classes.TESTS, place.coverage.unit)
                kind == SourceKind.TEST_FIXTURES -> unbuilt(worktree, module, variant, Classes.FIXTURES, place.coverage.fixtures)
                else -> null
            }
        val generates = held?.takeIf { it.generated }
        val unbuilt =
            listOfNotNull(
                if (mainClasses.isEmpty()) unbuilt(worktree, module, variant, Classes.MAIN, main.orEmpty() + place.coverage.main) else null,
                held?.takeIf { kind != SourceKind.TEST_FIXTURES && testClasses.isEmpty() }
            ) +
                (stood.values + lending + joined).mapNotNull { it.unbuilt }
        val stale = (stood.values + lending + joined).flatMap { it.stale }.distinct()
        val apart = kind != SourceKind.MAIN && mainClasses.isNotEmpty()
        val beneath =
            if (apart) {
                built(
                    worktree,
                    ownRoot,
                    module,
                    variant,
                    Classes.MAIN,
                    main.orEmpty() + place.coverage.main,
                    builds.first()
                )
            } else {
                null
            }
        val timed =
            model.libraries.zip(offered).map { (library, offer) ->
                when (library) {
                    is Dependency ->
                        depended(worktree, place.root, library.module, variant, checkNotNull(offer))
                            ?.let { read(worktree, place.root, it, offer.entries) }

                    is Jars ->
                        library.local
                            ?.takeIf { library.gone == null && (it.fixtures || it.module != module) }
                            ?.let {
                                named(worktree, place.root, it, variant, library.paths)?.let { found ->
                                    read(worktree, place.root, found, library.paths)
                                }
                            }
                }
            }
        val depended = timed.filterNotNull()
        val built = (listOfNotNull(beneath) + depended + (stood.values + lending + joined).mapNotNull { it.built }).distinctBy { it.set }
        val scoped = { dir: String -> variant.takeIf { varies(worktree, dir) }.orEmpty() }
        val had =
            listOfNotNull(Had(module, variant, false, beneath, mainClasses).takeIf { apart }) +
                model.libraries.zip(offered).mapIndexedNotNull { index, (library, offer) ->
                    when (library) {
                        is Dependency -> Had(library.module, scoped(library.module), false, timed[index], checkNotNull(offer).entries)

                        is Jars ->
                            library.local
                                ?.takeIf { timed[index] != null }
                                ?.let { Had(it.module, it.variant ?: scoped(it.module), it.fixtures, timed[index], library.paths) }
                    }
                } +
                stood.map { (library, found) ->
                    checkNotNull(library.gone).let { Had(it.module, it.variant ?: scoped(it.module), it.fixtures, found) }
                } +
                lending.mapIndexed { index, found -> Had(lenders[index], scoped(lenders[index]), true, found) } +
                joined.mapIndexed { index, found -> Had(added[index], scoped(added[index]), false, found) }
        val unsure = unsure(worktree, place.root, had)
        val standing =
            (stood.values + lending + joined).map { listOf(it.entries, it.written) } + stale.map { it to it.toFile().lastModified() } + unbuilt +
                listOfNotNull(generates) + built
        val entries = newer.toMutableSet()
        model.libraries.zip(offered).forEach { (library, offer) ->
            entries += (library as? Jars)?.let { it.paths + stood[it]?.entries.orEmpty() } ?: checkNotNull(offer).entries
        }
        entries += own
        val fixed =
            lending.filterIndexed { index, _ -> lenders[index] == module }.flatMap { it.entries } +
                model.libraries
                    .filterIsInstance<Jars>()
                    .filter { it.local?.fixtures == true && it.local.module == module }
                    .flatMap { it.paths + stood[it]?.entries.orEmpty() }
        val friendly = friendly(project, kind, variant, suite)
        val friends =
            when {
                friendly == null -> own

                kind == SourceKind.MAIN -> own

                else ->
                    befriended(worktree, friendly, own - self.toSet(), project?.offers.orEmpty()) +
                        self +
                        befriended(worktree, friendly, fixed, project?.fixtures.orEmpty())
            }
        val generated = generated(worktree, entries)
        val classes = listing(entries.toList(), worktree.root, built, generated)
        val stamp =
            listOf(
                place.directory,
                model.name,
                written,
                borrowed,
                newer.hashCode(),
                beyond?.directory,
                checks.hashCode(),
                standing.hashCode(),
                classes.contents,
                generated.hashCode(),
                generated.map { it.jar.toFile().lastModified() }.hashCode(),
                friends.hashCode(),
                unsure.hashCode()
            )
                .joinToString("|")
        val modelled = place.coverage.takeIf { it.main.isNotEmpty() } ?: covered
        val resources =
            modelled?.resources.orEmpty().map(worktree.root.resolve(module)::resolve) +
                modelled?.generated.orEmpty().map(ownRoot.resolve(module)::resolve)
        if (last?.stamp == stamp) {
            return if (last.classes == classes) last else last.copy(classes = classes)
        }
        val directory = worktree.root.resolve(module)
        val folders =
            TestFolders(
                (place.coverage.unit + suited).map(directory::resolve),
                place.coverage.instrumented.map(directory::resolve),
                place.coverage.fixtures.map(directory::resolve),
            )
        val listed = if (place.coverage.main.isEmpty()) outputs else emptyList()
        val named = model.libraries.filterIsInstance<Jars>().filter { directory(it.key) == module }.flatMap { it.paths }
        val itself =
            model.libraries
                .zip(offered)
                .filter { (library, _) -> (library as? Dependency)?.module == module && mainClasses.any { it.name != RESOURCE_CLASSES } }
                .flatMap { (_, offer) -> checkNotNull(offer).entries }
        val unseen = { entry: Path -> if (entry in own) entry.name == RESOURCE_CLASSES && entry !in listed else entry in itself }
        val given = kind == SourceKind.MAIN || (listed + named).any { it.name == RESOURCE_CLASSES }
        val withheld = if (given) emptyList() else entries.filter(unseen)
        return ModuleClasspath(
            module,
            place.test || beyond != null,
            model.android,
            model.boot,
            entries.toList(),
            friends.distinct(),
            model.compileTarget,
            model.manifest,
            model.lint,
            place.directory,
            stamp,
            visible.map(worktree.root.resolve(module)::resolve),
            compiled,
            (known + added).toList(),
            beyond == null,
            checks,
            place.coverage.variant,
            model.library,
            SourceFacts(kind, resources, model.annotations, model.desugaring, model.backported, folders, withheld),
            unbuilt,
            stale,
            generates,
            classes,
            built,
            generated,
            assumed,
            unsure = unsure,
        )
    }

    private fun unsure(worktree: Worktree, root: Path, had: List<Had>): List<String> {
        val untimed =
            had
                .filter { it.timed == null && undated(worktree, it.module, it.entries) }
                .map { set(worktree, it.module, it.variant, if (it.fixtures) Classes.FIXTURES else Classes.MAIN, emptyList()) { false }.named }
        val unread =
            had
                .filter { it.timed?.inputs == null && !modeled(worktree, root, it.module, it.fixtures) }
                .mapNotNull { it.timed?.set?.named }
        return untimed.distinct().map { "$UNCOMPARED $it are behind their sources, as nothing says when they were compiled" } +
            unread.distinct().map { "$UNCOMPARED $it are behind their sources, as no sync read what they are compiled from" }
    }

    private fun undated(worktree: Worktree, module: String, entries: List<Path>): Boolean {
        val owner = wiring(worktree).at(module)
        val roots = worktree.buildRoots()
        return entries.any { entry -> roots.firstOrNull(entry::startsWith)?.let { sourced(owner, it, entry) } != false }
    }

    private fun read(worktree: Worktree, root: Path, built: Built, files: List<Path>): Built {
        val owner = wiring(worktree).at(built.set.module) ?: return built
        val inputs = inputs(root, owner, files) ?: return built
        return built.copy(inputs = inputs.map { if (it.startsWith(root)) worktree.root.resolve(root.relativize(it)) else it })
    }

    private fun given(worktree: Worktree, project: ProjectWiring?, module: String, task: String, last: ModuleClasspath?): ModuleClasspath? {
        val reported = project?.classpaths?.get(task) ?: return null
        val root = worktree.root
        val wired = wiring(worktree)
        val middle = task.removePrefix(COMPILE).removeSuffix(KOTLIN_TASK)
        val variant = variantOf(worktree, project, module, middle)
        val rest = middle.drop(variant.length)
        val kind = SET_KINDS[rest] ?: SourceKind.UNIT_TESTS
        val named = project.friends?.get(task).orEmpty().toSet()
        val there = mutableListOf<Path>()
        val friends = mutableListOf<Path>()
        val held = linkedMapOf<Pair<String, Boolean>, MutableList<Path>>()
        val lacked = linkedSetOf<Pair<String, Boolean>>()
        val befriended = mutableSetOf<Pair<String, Boolean>>()
        val sets =
            reported.filter { !it.startsWith('/') }.associateWith { path ->
                wired.owner(path)?.takeIf { path in known(it) }?.let { owner -> owner to (owner.dir to fixtures(owner, path)) }
            }
        val owners = sets.values.filterNotNull().associate { (owner, set) -> set to owner }
        val compiling =
            sets.mapNotNullTo(mutableSetOf()) { (path, found) ->
                found?.takeIf { (owner, _) -> root.resolve(path).isDirectory() && !written(owner, root, root.resolve(path)) }?.second
            }
        for (path in reported) {
            val file = if (path.startsWith('/')) Path.of(path) else root.resolve(path)
            val set = sets[path]?.second
            if (set != null && path in named) {
                befriended += set
            }
            when {
                set in compiling -> lacked += checkNotNull(set)

                path.startsWith('/') || file.exists() || (set == null && path.endsWith(JAR)) -> {
                    there.add(file)
                    set?.let { held.getOrPut(it) { mutableListOf() }.add(file) }
                    if (path in named) {
                        friends.add(file)
                    }
                }

                set != null -> lacked += set
            }
        }
        val label = variant.replaceFirstChar(Char::lowercase)
        val ownMain = module to false
        val ownFixtures = module to true
        val scope = { dir: String -> label.takeIf { varies(worktree, dir) }.orEmpty() }
        val uncompiled =
            sets
                .mapNotNull { (path, found) -> found?.let { (owner, set) -> uncompiled(worktree, owner, set, scope(set.first), path) } }
                .filter { it.first in held.keys && (it.first != ownMain || kind != SourceKind.MAIN) }
                .toMap()
        val standing =
            (lacked - held.keys).filter { it != ownMain }.associateWith { (dir, fixtures) ->
                val scoped = label.takeIf { varies(worktree, dir) }
                stand(worktree, root, Local(dir, scoped, fixtures), scoped.orEmpty())
            }
        val base = root.resolve(module)
        val sourced = { name: String -> project.sources?.get(name).orEmpty().map(root::resolve).filter { it.startsWith(base) } }
        val mine = sourced(task)
        val main = if (kind == SourceKind.MAIN) emptyList() else sourced("$COMPILE$variant$KOTLIN_TASK")
        val shared =
            if (kind != SourceKind.TEST_FIXTURES && ownFixtures in held.keys + lacked) {
                sourced("$COMPILE$variant${Classes.FIXTURES.android}$KOTLIN_TASK")
            } else {
                emptyList()
            }
        val made =
            listOfNotNull(project.outputs[task], project.outputs["$COMPILE$middle$JAVAC"], project.outputs["$COMPILE$middle$JAVA"])
                .map(root::resolve)
                .filter { it.exists() }
        val own = if (made.all { written(project, root, it) }) made else emptyList()
        val relative = mine.map { base.relativize(it).toString() }
        val suite = middle.replaceFirstChar(Char::lowercase)
        val classes =
            when (kind) {
                SourceKind.MAIN -> Classes.MAIN
                SourceKind.TEST_FIXTURES -> Classes.FIXTURES
                SourceKind.UNIT_TESTS, SourceKind.INSTRUMENTATION_TESTS, SourceKind.UNKNOWN_TEST -> Classes.TESTS
            }
        val itself =
            when (rest) {
                in STANDARD -> unbuilt(worktree, module, label, classes, relative)

                else ->
                    uncompiled(worktree, module, suite, relative.firstOrNull().orEmpty())
                        ?: Unbuilt(module, "$suite classes", mine, null, project.build)
            }
        val missing = kind != SourceKind.MAIN && ownMain in lacked - held.keys
        val unbuilt =
            listOfNotNull(
                if (missing) unbuilt(worktree, module, label, Classes.MAIN, main.map { base.relativize(it).toString() }) else null,
                itself.takeIf { own.isEmpty() }
            ) + standing.values.mapNotNull { it.unbuilt } + uncompiled.values
        val entries = (there + standing.values.flatMap { it.entries } + own).distinct()
        val friendly = (friends + standing.filterKeys { it in befriended }.values.flatMap { it.entries } + own).distinct()
        val timed =
            held
                .filterKeys { it != ownMain || kind != SourceKind.MAIN }
                .mapValues { (set, files) ->
                    val local = Local(set.first, null, set.second)
                    val jars = files.filter { it.name.endsWith(JAR) }
                    val (oldest, newest) = if (jars.isEmpty()) timed("$root|${set.first}|${set.second}|$task", files) else 0L to 0L
                    val found =
                        if (jars.isNotEmpty()) {
                            named(worktree, root, local, label, jars)
                        } else {
                            val theirs = if (set.second) Classes.FIXTURES else Classes.MAIN
                            val directories = if (set.second) FIXTURE_DIRECTORIES else MAIN_DIRECTORIES
                            built(
                                worktree,
                                root,
                                set.first,
                                scope(set.first),
                                theirs,
                                directories,
                                newest
                            )
                        }
                    found?.copy(
                        inputs = owners[set]?.let { inputs(root, it, files) },
                        oldest = jars.minOfOrNull { it.toFile().lastModified() } ?: oldest,
                        held = held(root, owners[set], files),
                    )
                }
        val built = timed.values.filterNotNull() + standing.values.mapNotNull { it.built }
        val untimed =
            (timed.filterValues { it == null }.keys + standing.filterValues { it.built == null && it.unbuilt == null }.keys)
                .filter { set -> set !in uncompiled.keys }
                .filter { set -> sets.any { (path, found) -> found?.second == set && sourced(found.first, root, root.resolve(path)) != false } }
        val unread =
            timed.filter { (set, found) -> found != null && found.inputs == null && !modeled(worktree, root, set.first, set.second) }.keys
        val titled = { set: Pair<String, Boolean> ->
            set(worktree, set.first, scope(set.first), if (set.second) Classes.FIXTURES else Classes.MAIN, emptyList()) { false }.named
        }
        val unsure =
            untimed.map { "$UNCOMPARED ${titled(it)} are behind their sources, as nothing says when they were compiled" } +
                unread.map { "$UNCOMPARED ${titled(it)} are behind their sources, as no sync read what they are compiled from" }
        count(HELD, root, timed.keys + standing.filterValues { it.entries.isNotEmpty() }.keys)
        count(UNTIMED, root, untimed)
        count(UNREAD, root, unread)
        val stale = standing.values.flatMap { it.stale }.distinct()
        val generated = generated(worktree, entries)
        val listed = listing(entries, root, built, generated)
        val written = entries.filter { it.startsWith(root) && it.name.endsWith(JAR) }.map { it.toFile().lastModified() }
        val absent = entries.filter { it.startsWith(root) && it.name.endsWith(JAR) && !it.exists() }
        val vanished = absent.filter { last != null && it in last.entries && it !in last.absent }
        val stamp =
            listOf(
                task,
                reported.hashCode(),
                entries.hashCode(),
                written.hashCode(),
                vanished.hashCode(),
                standing.values.map { listOf(it.entries, it.written) }.hashCode(),
                stale.map { it to it.toFile().lastModified() }.hashCode(),
                unbuilt.hashCode(),
                built.hashCode(),
                listed.contents,
                generated.hashCode(),
                friendly.hashCode(),
                unsure.hashCode()
            )
                .joinToString("|")
        if (last?.stamp == stamp) {
            return if (last.classes == listed) last else last.copy(classes = listed)
        }
        val compiled = compiled("$root|$module|$task", own)
        val inputs = project.sources?.get(task)?.let { made(root, project, it) }
        return ModuleClasspath(
            module = module,
            test = kind != SourceKind.MAIN,
            android = varies(worktree, module),
            boot = emptyList(),
            entries = entries,
            friends = friendly,
            compileTarget = "",
            manifest = null,
            lint = LintOptions(emptyList(), false, false, emptyMap(), false, false),
            origin = base,
            stamp = stamp,
            sources = (main + mine + shared).distinct(),
            compiled = compiled,
            uses = (held.keys + lacked).map { it.first }.filter { it != module }.distinct(),
            modeled = true,
            checks = emptyList(),
            variant = label,
            library = false,
            facts = SourceFacts(kind, emptyList(), emptyList(), null, emptyList(), TestFolders.NONE, emptyList()),
            unbuilt = unbuilt,
            stale = stale,
            generates = itself.takeIf { it.generated },
            classes = listed,
            built = built.distinctBy { it.set },
            resources = generated,
            assumed = null,
            task = task,
            inputs = inputs,
            itself = Built(itself, compiled, root, inputs, held = held(root, project, own)).takeIf { own.isNotEmpty() },
            absent = absent,
            vanished = vanished,
            unsure = unsure,
        )
    }

    private fun uncompiled(
        worktree: Worktree,
        owner: ProjectWiring,
        set: Pair<String, Boolean>,
        variant: String,
        path: String
    ): Pair<Pair<String, Boolean>, Unbuilt>? {
        val root = worktree.root
        val directory = root.resolve(path)
        if (path.endsWith(JAR) || directory.exists() || sourced(owner, root, directory) != true) {
            return null
        }
        val task = owner.outputs.entries.first { root.resolve(it.value) == directory }.key
        val kotlin = COMPILE + task.removePrefix(COMPILE).removeSuffix(JAVAC).removeSuffix(JAVA).removeSuffix(KOTLIN_TASK) + KOTLIN_TASK
        val sources = owner.sources?.get(kotlin).orEmpty().map(root::resolve).filter { it.isDirectory() }
        val named = set(worktree, set.first, variant, if (set.second) Classes.FIXTURES else Classes.MAIN, emptyList()) { false }
        return set to named.copy(sources = sources, task = "${owner.path.trimEnd(':')}:$task")
    }

    private fun modeled(worktree: Worktree, root: Path, module: String, fixtures: Boolean): Boolean =
        if (fixtures) {
            fixtureModels(worktree, module).any { it.fixtures.isNotEmpty() }
        } else {
            mainCoverage(root, wiring(worktree).at(module)) != null
        }

    private fun inputs(root: Path, owner: ProjectWiring, files: List<Path>): List<Path>? {
        val sources = owner.sources ?: return null
        val tasks = files.map { compilers(root, owner, sources.keys, it) }
        val task = tasks.flatten().distinct().singleOrNull()?.takeIf { tasks.none(Set<String>::isEmpty) } ?: return null
        return made(root, owner, sources.getValue(task))
    }

    private fun compilers(root: Path, owner: ProjectWiring, tasks: Set<String>, file: Path): Set<String> {
        val path = root.relativize(file).toString()
        val kotlin = { middle: String -> "$COMPILE$middle$KOTLIN_TASK" }
        val middle = { compiler: String -> compiler.removePrefix(COMPILE).removeSuffix(JAVAC).removeSuffix(JAVA).removeSuffix(KOTLIN_TASK) }
        val writing = owner.outputs.filterValues { it == path }.keys.map { kotlin(middle(it)) }
        val jarred =
            listOfNotNull(owner.builders[path]?.substringAfterLast(':'))
                .filter { it.endsWith(JAR_TASK, ignoreCase = true) }
                .map { kotlin(it.dropLast(JAR_TASK.length).replaceFirstChar(Char::uppercase)) }
        val segments = root.resolve(owner.dir).relativize(file).map(Path::toString).toSet()
        val placed = tasks.filter { it.removePrefix(COMPILE).removeSuffix(KOTLIN_TASK).replaceFirstChar(Char::lowercase) in segments }
        return (writing + jarred + placed).filterTo(mutableSetOf()) { it in tasks }
    }

    private fun made(root: Path, project: ProjectWiring, sources: List<String>): List<Path> =
        madeFrom(root.resolve(project.dir), sources.map(root::resolve))

    private fun known(project: ProjectWiring): Set<String> =
        (project.offers.flatten() + project.fixtures.flatten() + project.classes + project.outputs.values).toSet()

    private fun fixtures(project: ProjectWiring, path: String): Boolean =
        path in project.fixtures.flatten() || project.outputs.any { (task, output) -> output == path && FIXTURES_SUFFIX in task }

    private fun variantOf(worktree: Worktree, project: ProjectWiring, module: String, middle: String): String {
        if (!varies(worktree, module)) {
            return ""
        }
        return project.compiles
            .filter { it.endsWith(KOTLIN_TASK) }
            .map { it.removePrefix(COMPILE).removeSuffix(KOTLIN_TASK) }
            .filter { it.isNotEmpty() && middle.startsWith(it) }
            .minByOrNull { it.length }
            .orEmpty()
    }

    private fun generated(worktree: Worktree, entries: Collection<Path>): List<ResourceClass> {
        val wired = wiring(worktree)
        val roots = worktree.buildRoots()
        val found =
            entries.mapNotNull { entry ->
                val root = roots.firstOrNull(entry::startsWith) ?: return@mapNotNull null
                val jar = root.relativize(entry).toString()
                val project = wired.owner(jar) ?: return@mapNotNull null
                val task = project.compile?.resources?.get(jar) ?: return@mapNotNull null
                val directories =
                    resourceDirectories(root, project, task.variant).map(worktree.root.resolve(project.dir)::resolve).filter { it.isDirectory() }
                val set =
                    Unbuilt(
                        project.dir,
                        "${task.variant} resource class",
                        directories,
                        project.named(task.task).removeSuffix(project.elsewhere),
                        project.build
                    )
                ResourceClass(set, entry) to task.transitive
            }
        val every = found.flatMap { (generated, _) -> generated.set.sources }.distinct()
        return found.map { (generated, transitive) -> if (transitive) generated.copy(set = generated.set.copy(sources = every)) else generated }
    }

    private fun resourceDirectories(root: Path, project: ProjectWiring, variant: String): List<String> =
        project.compile
            ?.models
            .orEmpty()
            .firstNotNullOfOrNull { location -> coverage(root.resolve(location))?.takeIf { it.main.isNotEmpty() && it.variant == variant } }
            ?.resources
            ?.filter { !it.startsWith("/") }
            ?: RESOURCE_DIRECTORIES

    private fun friendly(project: ProjectWiring?, kind: SourceKind, variant: String, suite: String?): List<String>? {
        val classes =
            when (kind) {
                SourceKind.MAIN -> Classes.MAIN
                SourceKind.UNIT_TESTS -> Classes.TESTS
                SourceKind.TEST_FIXTURES -> Classes.FIXTURES
                SourceKind.INSTRUMENTATION_TESTS, SourceKind.UNKNOWN_TEST -> null
            }
        val middle = suite ?: classes?.let { if (variant.isEmpty() || variant == JVM_MAIN) it.jvm else variant + it.android } ?: return null
        return project?.friends?.entries?.firstOrNull { it.key.equals("compile${middle}Kotlin", ignoreCase = true) }?.value
    }

    private fun befriended(worktree: Worktree, friendly: List<String>, classes: List<Path>, offers: List<List<String>>): List<Path> {
        val roots = worktree.buildRoots()
        val named = classes.flatMap { entry -> roots.filter(entry::startsWith).map { it.relativize(entry).toString() } } + offers.flatten()
        return if (named.any(friendly::contains)) classes else emptyList()
    }

    private fun built(
        worktree: Worktree,
        root: Path,
        module: String,
        variant: String,
        classes: Classes,
        sources: List<String>,
        compiled: Long
    ): Built? =
        if (compiled > 0) Built(set(worktree, module, variant, classes, sources) { false }, compiled, root) else null

    private fun depended(worktree: Worktree, root: Path, module: String, usual: String, offer: Offered): Built? {
        val project = wiring(worktree).at(module)
        val sources = mainCoverage(root, project)?.main ?: MAIN_DIRECTORIES
        return built(worktree, root, module, usual.takeIf { varies(worktree, module) }.orEmpty(), Classes.MAIN, sources, offer.compiled)
            ?.copy(oldest = offer.oldest, held = held(root, project, offer.entries))
    }

    private fun held(root: Path, project: ProjectWiring?, files: List<Path>): List<Held> =
        files.map { file ->
            val path = root.relativize(file).toString()
            val written = if (path.endsWith(JAR)) file.toFile().lastModified() else timed("$root|$path", listOf(file)).first
            val compiler = project?.outputs?.entries?.firstOrNull { it.value == path }?.let { "${project.path.trimEnd(':')}:${it.key}" }
            Held(file, written, project?.builders?.get(path) ?: compiler)
        }

    private fun named(worktree: Worktree, root: Path, local: Local, usual: String, paths: List<Path>): Built? {
        val variant = local.variant ?: usual.takeIf { varies(worktree, local.module) }.orEmpty()
        val written = paths.fold(0L) { latest, jar -> maxOf(latest, jar.toFile().lastModified()) }
        val project = wiring(worktree).at(local.module)
        val held = held(root, project, paths)
        if (!local.fixtures) {
            val sources = mainCoverage(root, project)?.main ?: MAIN_DIRECTORIES
            return built(worktree, root, local.module, variant, Classes.MAIN, sources, written)?.copy(held = held)
        }
        val sources = fixtureModels(worktree, local.module).flatMap { it.fixtures }.ifEmpty { FIXTURE_DIRECTORIES }
        return built(worktree, root, local.module, variant, Classes.FIXTURES, sources, written)?.copy(held = held)
    }

    private fun stand(worktree: Worktree, root: Path, local: Local, usual: String): Stood {
        if (!local.fixtures) {
            val found =
                listOf(root, worktree.root)
                    .distinct()
                    .map { it to offer(worktree, it, local.module) }
                    .firstOrNull { it.second.entries.isNotEmpty() }
            val offer = found?.second
            val sources = mainCoverage(root, wiring(worktree).at(local.module))?.main ?: MAIN_DIRECTORIES
            val lacked = if (offer == null) unbuilt(worktree, local.module, local.variant ?: usual, Classes.MAIN, sources) else null
            val built =
                found?.let { (under, offered) ->
                    depended(worktree, under, local.module, local.variant ?: usual, offered)?.let { read(worktree, under, it, offered.entries) }
                }
            return Stood(offer?.entries.orEmpty(), offer?.written ?: 0, emptyList(), lacked, built)
        }
        val models = fixtureModels(worktree, local.module)
        val sources = models.flatMap { it.fixtures }.ifEmpty { FIXTURE_DIRECTORIES }
        val lent = lend(worktree, local.module, local.variant, models) ?: offeredFixtures(worktree, root, local.module)
        val lacked = if (lent == null) unbuilt(worktree, local.module, local.variant.orEmpty(), Classes.FIXTURES, sources) else null
        val directories = sources.map(worktree.root.resolve(local.module)::resolve).distinct()
        val built =
            lent?.let { from ->
                built(worktree, from.root, local.module, local.variant.orEmpty(), Classes.FIXTURES, sources, from.compiled)
                    ?.let { read(worktree, from.root, it, from.entries) }
            }
        return Stood(lent?.entries.orEmpty(), lent?.written ?: 0, lent?.let { stale(worktree, directories, it) }.orEmpty(), lacked, built)
    }

    private fun offeredFixtures(worktree: Worktree, root: Path, module: String): Lent? {
        val offered = wiring(worktree).at(module)?.fixtures.orEmpty()
        return listOf(root, worktree.root).distinct().firstNotNullOfOrNull { under ->
            offered
                .map { jars -> jars.map(under::resolve) }
                .firstOrNull { jars -> jars.all { it.exists() } }
                ?.let { jars -> jars.maxOf { it.toFile().lastModified() }.let { written -> Lent(jars, written, under, written) } }
        }
    }

    private fun varies(worktree: Worktree, module: String): Boolean =
        wiring(worktree).at(module)?.compiles.orEmpty().any { task -> PLAIN_COMPILES.none { task.startsWith(it) } }

    private fun localOf(name: String): Local? {
        if (!name.startsWith(LOCAL)) {
            return null
        }
        val parts = name.removePrefix(LOCAL).split("::")
        val fixtures = parts.size > 1 && parts.last() == JVM_FIXTURES
        return Local(parts.first().trim(':').replace(':', '/'), parts.drop(1).dropLast(if (fixtures) 1 else 0).firstOrNull(), fixtures)
    }

    private fun fixtureModels(worktree: Worktree, module: String): List<Coverage> {
        val locations = wiring(worktree).at(module)?.compile?.models.orEmpty()
        return worktree
            .buildRoots()
            .flatMap { root -> locations.mapNotNull { location -> coverage(root.resolve(location))?.takeIf { it.fixtures.isNotEmpty() } } }
            .distinctBy { it.variant }
    }

    private fun lend(worktree: Worktree, module: String, variant: String?, models: List<Coverage>): Lent? {
        val roots = worktree.buildRoots()

        fun at(root: Path): Lent? {
            val model = models.firstOrNull { it.variant == variant } ?: models.firstOrNull()
            val directories =
                if (model == null || variant == null) {
                    fixtureOutputs(mainOutputs(worktree, root, module, variant)).filter {
                        variant == null ||
                            it.any { name -> name.toString() == variant + FIXTURES_SUFFIX }
                    }
                } else {
                    model.outputs.map { root.resolve(module).resolve(renamed(it, model.variant, variant)) }
                }
            val held = directories.filter(::holds)
            if (held.isEmpty()) {
                return null
            }
            val compiled = compiled("$root|$module|$variant|fixtures", held)
            return Lent(held, if (compiled > 0) compiled else held.maxOf { it.toFile().lastModified() }, root, compiled)
        }

        return at(roots.first()) ?: roots.drop(1).mapNotNull(::at).maxByOrNull { it.written }
    }

    private fun mainOutputs(worktree: Worktree, root: Path, module: String, variant: String?): List<Path> {
        val locations = wiring(worktree).at(module)?.compile?.models.orEmpty()
        val models =
            worktree
                .buildRoots()
                .flatMap { other -> locations.mapNotNull { location -> coverage(other.resolve(location))?.takeIf { it.main.isNotEmpty() } } }
        val model = models.firstOrNull { it.variant == variant } ?: models.firstOrNull() ?: return declaredOutputs(worktree, root, module)
        val base = root.resolve(module)
        return model.outputs.map { base.resolve(if (variant == null) it else renamed(it, model.variant, variant)) }
    }

    private fun holdsJava(directory: Path): Boolean =
        holds(directory, JAVA_SOURCE)

    private fun holds(directory: Path): Boolean =
        runCatching { Files.newDirectoryStream(directory).use { it.iterator().hasNext() } }.getOrDefault(false)

    private fun stale(worktree: Worktree, sources: List<Path>, lent: Lent): List<Path> =
        sources
            .flatMap { directory ->
                val newer =
                    runCatching {
                        Files
                            .find(directory, Int.MAX_VALUE, { file, facts ->
                                facts.isRegularFile && file.toString().endsWith(KOTLIN) && facts.lastModifiedTime().toMillis() > lent.written
                            })
                            .use { it.toList() }
                    }
                newer.getOrDefault(emptyList())
            }
            .filter { file ->
                lent.root == worktree.root ||
                    runCatching { Files.mismatch(file, lent.root.resolve(worktree.root.relativize(file))) != -1L }.getOrDefault(true)
            }
            .sorted()

    private fun unbuilt(worktree: Worktree, module: String, variant: String, classes: Classes, sources: List<String>): Unbuilt =
        set(worktree, module, variant, classes, sources) { it.any(::holdsJava) }

    private fun set(
        worktree: Worktree,
        module: String,
        variant: String,
        classes: Classes,
        sources: List<String>,
        java: (List<Path>) -> Boolean
    ): Unbuilt {
        val project = wiring(worktree).at(module)
        val plain = variant.isEmpty() || variant == JVM_MAIN
        val middle = if (plain) classes.jvm else variant + classes.android
        val directories = sources.map(worktree.root.resolve(module)::resolve).filter { it.isDirectory() }.distinct()
        val task =
            (if (java(directories)) COMPILERS.reversed() else COMPILERS).firstNotNullOfOrNull { compiler ->
                project?.compiles?.firstOrNull { it.equals("compile$middle$compiler", ignoreCase = true) }
            }
        return Unbuilt(
            module,
            if (plain) classes.label else "$variant ${classes.label}",
            directories,
            task?.let { "${project?.path.orEmpty().trimEnd(':')}:$it" },
            project?.build.orEmpty(),
            classes != Classes.MAIN && generates(project, middle),
        )
    }

    private fun generates(project: ProjectWiring?, named: String): Boolean =
        project?.generates.orEmpty().any { task -> COMPILERS.any { task.dropWhile(Char::isLowerCase).equals(named + it, ignoreCase = true) } }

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
            val there = jars.filterIndexed { index, _ -> written[index] != 0L }
            return Offered(there, written.fold(0L) { sum, at -> 31 * sum + at }, written.max(), written.max())
        }
        val (oldest, newest) = timed("$root|$module", declaredOutputs(worktree, root, module))
        return Offered(classOutputs(worktree, root, module), newest, newest, oldest)
    }

    private fun timed(key: String, directories: List<Path>): Pair<Long, Long> {
        val marked = compiled(key, directories)
        if (marked > 0) {
            return marked to marked
        }
        return listings.get(directories) { listed(directories) }
    }

    private fun listed(directories: List<Path>): Pair<Long, Long> {
        val written = mutableListOf<Long>()
        val keep = { file: Path, facts: BasicFileAttributes ->
            if (facts.isRegularFile && file.toString().endsWith(CLASS)) {
                written += facts.lastModifiedTime().toMillis()
            }
            false
        }
        directories.filter { it.isDirectory() }.forEach { directory -> Files.find(directory, Int.MAX_VALUE, keep).use { it.count() } }
        return (written.minOrNull() ?: 0) to (written.maxOrNull() ?: 0)
    }

    /**
     * Wait before caching the marker list. Another marker can appear within the same tick of the file system clock without
     * changing the directory timestamp.
     */
    private fun compiled(key: String, directories: List<Path>): Long {
        val holding = directories.map { it.resolve("META-INF") }
        val written = holding.map { it.toFile().lastModified() }
        val known = markers.getIfPresent(key)?.takeIf { it.written == written }?.files ?: marked(key, holding, written)
        return known.maxOfOrNull { it.toFile().lastModified() } ?: 0
    }

    private fun marked(key: String, holding: List<Path>, written: List<Long>): List<Path> {
        val files =
            holding
                .filter { it.isDirectory() }
                .flatMap { directory -> runCatching { directory.listDirectoryEntries("*.kotlin_module") }.getOrDefault(emptyList()) }
        if (files.isNotEmpty() && written.all { it < clock.millis() - SETTLED.toMillis() }) {
            markers.put(key, Marked(files, written))
        }
        return files
    }

    private fun testOutputs(main: List<Path>, variant: String): List<Path> =
        main
            .mapNotNull { output ->
                val at = (0 until output.nameCount).lastOrNull { output.getName(it).toString() == variant } ?: return@mapNotNull null
                val parent = output.root.resolve(output.subpath(0, at))
                val rest = if (at + 1 < output.nameCount) output.subpath(at + 1, output.nameCount).toString() else ""
                runCatching { parent.listDirectoryEntries().map { it.fileName.toString() } }
                    .getOrDefault(emptyList())
                    .filter { it.endsWith(UNIT_TEST) || (variant == JVM_MAIN && it == JVM_TEST) }
                    .sortedBy { if (it.startsWith(variant)) 0 else 1 }
                    .map { tests ->
                        val named =
                            rest
                                .replace(
                                    variant.replaceFirstChar(Char::uppercase),
                                    tests.replaceFirstChar(Char::uppercase)
                                )
                                .replace(variant, tests)
                        if (named.isEmpty()) parent.resolve(tests) else parent.resolve(tests).resolve(named)
                    }
                    .firstOrNull { it.isDirectory() }
            }
            .distinct()

    private fun suiteOutputs(main: List<Path>, variant: String, suite: String): List<Path> =
        main
            .mapNotNull { output ->
                val at = (0 until output.nameCount).lastOrNull { output.getName(it).toString() == variant } ?: return@mapNotNull null
                val parent = output.root.resolve(output.subpath(0, at)).resolve(suite)
                val rest = if (at + 1 < output.nameCount) renamed(output.subpath(at + 1, output.nameCount).toString(), variant, suite) else null
                (rest?.let(parent::resolve) ?: parent).takeIf { it.isDirectory() }
            }
            .distinct()

    private fun sourced(worktree: Worktree, project: ProjectWiring?, module: String, suite: String): List<String>? {
        val held = project?.sources?.entries?.firstOrNull { it.key.equals("compile${suite}Kotlin", ignoreCase = true) }?.value ?: return null
        val base = worktree.root.resolve(module)
        return held.map(worktree.root::resolve).filter { it.startsWith(base) }.map { base.relativize(it).toString() }
    }

    private fun roots(worktree: Worktree, module: String, directory: String): List<String> =
        SOURCE_ROOTS.map { "$directory/$it" }.filter { worktree.root.resolve(module).resolve(it).isDirectory() }.ifEmpty { listOf(directory) }

    private fun uncompiled(worktree: Worktree, module: String, suite: String, directory: String): Unbuilt? {
        val project = wiring(worktree).at(module)
        val task =
            COMPILERS.reversed().firstNotNullOfOrNull { compiler ->
                project?.compiles?.firstOrNull { it.equals("compile$suite$compiler", ignoreCase = true) }
            }
                ?: return null
        val held = sourced(worktree, project, module, suite) ?: roots(worktree, module, directory)
        val sources = held.map(worktree.root.resolve(module)::resolve).filter { it.isDirectory() }
        return Unbuilt(
            module,
            "$suite classes",
            sources,
            "${project?.path.orEmpty().trimEnd(':')}:$task",
            project?.build.orEmpty(),
            generates(project, suite),
        )
    }

    private fun fixtureOutputs(main: List<Path>): List<Path> =
        main
            .mapNotNull { output ->
                (output.nameCount - 1 downTo 1).firstNotNullOfOrNull { at ->
                    val name = output.getName(at).toString()
                    val fixtures = if (name == JVM_MAIN) JVM_FIXTURES else name + FIXTURES_SUFFIX
                    val rest = if (at + 1 < output.nameCount) output.subpath(at + 1, output.nameCount).toString() else null
                    val parent = output.root.resolve(output.subpath(0, at)).resolve(fixtures)
                    listOfNotNull(rest?.let { renamed(it, name, fixtures) }, rest)
                        .map(parent::resolve)
                        .ifEmpty { listOf(parent) }
                        .firstOrNull { it.isDirectory() }
                }
            }
            .distinct()

    private fun classOutputs(worktree: Worktree, root: Path, module: String): List<Path> {
        val project = wiring(worktree).at(module)
        val there = declaredOutputs(worktree, root, module).filter { it.exists() }
        return if (there.all { written(project, root, it) }) there else emptyList()
    }

    private fun written(project: ProjectWiring?, root: Path, directory: Path): Boolean =
        holds(directory, CLASS) || sourced(project, root, directory) != true

    private fun sourced(project: ProjectWiring?, root: Path, directory: Path): Boolean? {
        val task = project?.outputs?.entries?.firstOrNull { root.resolve(it.value) == directory }?.key ?: return null
        val kotlin = task.endsWith(KOTLIN_TASK)
        val beside = if (kotlin) task else COMPILE + task.removePrefix(COMPILE).removeSuffix(JAVAC).removeSuffix(JAVA) + KOTLIN_TASK
        val sources = project.sources?.get(beside)?.map(root::resolve) ?: return null
        return sources.any { holds(it, if (kotlin) KOTLIN_SOURCE else JAVA_SOURCE) }
    }

    private fun holds(directory: Path, suffix: String): Boolean =
        runCatching {
            Files.find(directory, Int.MAX_VALUE, { file, facts ->
                facts.isRegularFile && file.toString().endsWith(suffix)
            }).use { it.findAny().isPresent }
        }
            .getOrDefault(false)

    private fun declaredOutputs(worktree: Worktree, root: Path, module: String): List<Path> {
        val project = wiring(worktree).at(module)
        val main =
            mainCoverage(root, project)
                ?: return project?.classes?.ifEmpty { project.offers.firstOrNull().orEmpty() }.orEmpty().map(root::resolve)
        val base = root.resolve(module)
        return main.outputs.map { base.resolve(it) }
    }

    private fun mainCoverage(root: Path, project: ProjectWiring?): Coverage? =
        project?.compile?.models.orEmpty().firstNotNullOfOrNull { location -> coverage(root.resolve(location))?.takeIf { it.main.isNotEmpty() } }
}

private const val COMPILE = "compile"
private const val FACTS = "unix:dev,ino,size,lastModifiedTime,ctime"

private fun modelFiles(variant: String): List<String> =
    listOf(MODEL_MARKER, "$variant.xml", "$variant-artifact-libraries.xml", "$variant-artifact-dependencies.xml")
private const val UNCOMPARED = "cannot tell whether"
private const val HELD = "held"
private const val UNTIMED = "untimed"
private const val UNREAD = "unread"
private const val KOTLIN_TASK = "Kotlin"
private const val JAVAC = "JavaWithJavac"
private const val JAVA = "Java"
private const val JAR = ".jar"
private const val CLASS = ".class"
private const val KOTLIN_SOURCE = ".kt"
private const val JAVA_SOURCE = ".java"

private val SET_KINDS =
    mapOf(
        "" to SourceKind.MAIN,
        "UnitTest" to SourceKind.UNIT_TESTS,
        "Test" to SourceKind.UNIT_TESTS,
        "TestFixtures" to SourceKind.TEST_FIXTURES,
        "AndroidTest" to SourceKind.INSTRUMENTATION_TESTS,
    )
private val STANDARD = setOf("", "UnitTest", "Test", "TestFixtures")
private const val PROJECT = "project:"
private const val FIXTURES = "fixtures:"
private const val FIXTURES_SUFFIX = "TestFixtures"
private const val JVM_FIXTURES = "testFixtures"
private const val LIBRARY = "library:"
private const val DESUGARS_LIBRARY = "full"
private const val LINT_CHECKS = "lint:"
private const val RESOURCE_CLASSES = "R.jar"

private const val LOCAL = ":@@"

internal const val LOOKED = "classpaths looked at"

internal const val LISTED = "class directories listed"

private fun keyOf(name: String): String =
    if (name.startsWith(LOCAL)) {
        PROJECT + name.removePrefix(LOCAL).substringBeforeLast("::")
    } else {
        LIBRARY + name.split(':').take(2).joinToString(":")
    }

private fun renamed(path: String, from: String, to: String): String =
    path.replace(from.replaceFirstChar(Char::uppercase), to.replaceFirstChar(Char::uppercase)).replace(from, to)

private val MAIN_DIRECTORIES = listOf("src/main/java", "src/main/kotlin")
private val FIXTURE_DIRECTORIES = listOf("src/testFixtures/java", "src/testFixtures/kotlin")

private val SOURCE_ROOTS = listOf("java", "kotlin")

private val RESOURCE_DIRECTORIES = listOf("src/main/res")

/** Keep both Java suffixes after Kotlin. Mixed source sets search in reverse because Java compiles last. */
private val COMPILERS = listOf("Kotlin", "Java", "JavaWithJavac")
private const val JAR_TASK = "jar"

private val PLAIN_COMPILES = listOf("compileKotlin", "compileJava", "compileTest")
private const val UNIT_TEST = "UnitTest"
private const val JVM_MAIN = "main"
private const val JVM_TEST = "test"
private val MODELED = setOf("main", "test")
private const val TEST_KIND = "test"

private val SETTLED = Duration.ofSeconds(2)

private val KINDS = mapOf(MAIN_SOURCES to "main", "src/test" to TEST_KIND)

private val LIBRARIES = setOf("LIBRARY", "JAVA_LIBRARY")
