package com.toasttab.entangler.workspace

import com.toasttab.entangler.FRESH
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.bool
import com.toasttab.entangler.list
import com.toasttab.entangler.lists
import com.toasttab.entangler.long
import com.toasttab.entangler.obj
import com.toasttab.entangler.str
import com.toasttab.entangler.strings
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.util.Base64

internal class Patterns(
    includes: List<String>,
    excludes: List<String>
) {
    private val included = includes.map(::antRegex)
    private val excluded = excludes.map(::antRegex)

    fun allow(path: String): Boolean =
        (included.isEmpty() || included.any { it.matches(path) }) && excluded.none { it.matches(path) }
}

internal fun antRegex(pattern: String): Regex {
    val parts = (if (pattern.endsWith('/')) "$pattern**" else pattern).split('/')
    return Regex(
        buildString {
            parts.forEachIndexed { index, part ->
                val last = index == parts.lastIndex
                if (part == "**") {
                    append(if (last) ".*" else "(?:[^/]+/)*")
                } else {
                    append(part.split('*').joinToString("[^/]*") { name -> name.split('?').joinToString("[^/]") { Regex.escape(it) } })
                    if (!last) {
                        append('/')
                    }
                }
            }
        }
    )
}

internal class Tree(
    val path: String,
    val patterns: Patterns
) {
    /** Returns [relPath] relative to this tree, or null if the tree doesn't include it. */
    fun inside(relPath: String): String? {
        val inside =
            when {
                relPath == path -> return relPath.substringAfterLast('/')
                path.isEmpty() -> relPath
                relPath.startsWith(path) && relPath[path.length] == '/' -> relPath.substring(path.length + 1)
                else -> return null
            }
        return inside.takeIf(patterns::allow)
    }

    fun covers(relPath: String): Boolean =
        inside(relPath) != null
}

internal class DetektTask(
    val name: String,
    val typed: Boolean,
    val checked: Boolean,
    val configs: List<String>,
    val baseline: String?,
    val buildUponDefaultConfig: Boolean,
    val jvmTarget: String?,
    private val sources: List<Tree>,
    private val patterns: Patterns,
) {
    fun covers(relPath: String): Boolean =
        sources.any { tree -> tree.inside(relPath)?.let(patterns::allow) == true }

    fun configuredLike(other: DetektTask): Boolean =
        configs == other.configs && baseline == other.baseline && buildUponDefaultConfig == other.buildUponDefaultConfig
}

internal class DetektWiring(
    val version: String?,
    val plugins: List<String>,
    tasks: List<DetektTask>
) {
    private val untyped = tasks.filter { !it.typed }.sortedBy { it.name }
    val plain: List<DetektTask> = untyped.filter { it.checked }.ifEmpty { untyped }
    val typed: List<DetektTask> = tasks.filter { it.typed && (it.checked || untyped.none(it::configuredLike)) }.sortedBy { it.name }

    fun task(relPath: String, typed: Boolean): DetektTask? =
        (if (typed) this.typed else plain).firstOrNull { it.covers(relPath) }

    /**
     * Returns true if all tasks of the selected kind have the same configuration, so any task covering a file can check it.
     * Selects type-aware tasks when typed is true and plain tasks otherwise.
     */
    fun alike(typed: Boolean): Boolean =
        (if (typed) this.typed else plain).let { tasks -> tasks.all { it.configuredLike(tasks.first()) } }
}

internal class LintWiring(
    val agp: String?,
    val version: String?,
    val checks: List<String>,
    val config: String?,
    val baseline: String?,
    val models: List<String>,
    val libraries: Map<String, List<String>>,
    val variants: Map<String, List<String>>,
    val groovy: List<String>
)

internal class SpotlessStep(
    val name: String,
    val state: String
)

internal class SpotlessFormat(
    val name: String,
    val ending: String,
    val encoding: String,
    val targets: List<Tree>,
    private val excluded: List<Tree>,
    val steps: List<SpotlessStep>,
    val unable: String?,
) {
    fun covers(relPath: String): Boolean =
        targets.any { it.covers(relPath) } && excluded.none { it.covers(relPath) }
}

internal class SpotlessWiring(
    val lib: List<String>,
    val formats: List<SpotlessFormat>
) {
    fun formats(relPath: String): List<SpotlessFormat> =
        formats.filter { it.covers(relPath) }
}

internal class StepState(
    val bytes: ByteArray,
    val local: List<String>,
    val fetched: List<String>
)

internal class BufModule(
    val dir: String,
    val name: String,
    val linted: Boolean
)

internal class BufWiring(
    val dir: String,
    val exe: String?,
    val config: String?,
    val configHash: String?,
    val formats: Boolean,
    val workspaceFile: Boolean,
    val modules: List<BufModule>,
    val workspace: String?,
    val unable: String?,
) {
    /**
     * Returns the directory the build lints for the protobuf file at [relPath]. In a workspace, this is the containing module with the
     * protobuf plugin. Otherwise it's the project directory. Returns null for other files or paths outside the linted directories.
     */
    fun holder(relPath: String): String? {
        if (!relPath.endsWith(PROTO)) {
            return null
        }
        val directories = if (workspace == null) listOf(dir) else modules.filter { it.linted }.map { it.dir }
        return directories.firstOrNull { it.isEmpty() || relPath.startsWith("$it/") }
    }
}

internal class ProjectWiring(
    val build: String,
    val path: String,
    val dir: String,
    val script: String?,
    val scriptHash: String,
    val sets: List<String>?,
    val synced: Instant,
    val included: List<String>,
    val detekt: DetektWiring?,
    val lint: LintWiring?,
    val spotless: SpotlessWiring?,
    val buf: BufWiring?,
    val offers: List<List<String>>,
    val classes: List<String>,
    val tasks: Map<String, Set<String>>,
    val umbrellas: Set<String>,
)

internal class Follow(
    val tool: String,
    val version: String,
    val catalog: String,
    val key: String
)

internal class BuildModel(
    val follows: List<Follow>,
    val states: Map<String, StepState>,
    entries: List<ProjectWiring>
) {
    private val byDir: Map<String, List<ProjectWiring>> = entries.sortedByDescending { it.synced }.groupBy { it.dir }
    val synced: Instant = entries.maxOfOrNull { it.synced } ?: Instant.EPOCH
    val included: List<String> = entries.firstOrNull { it.path == ":" }?.included.orEmpty()

    fun at(dir: String): List<ProjectWiring> =
        byDir[dir].orEmpty()

    fun latest(): List<ProjectWiring> =
        byDir.values.map { it.first() }
}

internal class WiringReader {
    private val strings = HashMap<String, String>()
    private val patterns = HashMap<Pair<List<String>, List<String>>, Patterns>()
    private val sets = HashMap<List<String>, Set<String>>()

    fun build(build: String, source: JsonObject): BuildModel {
        val follows =
            source.list("follows").filterIsInstance<JsonObject>().mapNotNull { follow ->
                Follow(
                    follow.str("tool") ?: return@mapNotNull null,
                    follow.str("version").orEmpty(),
                    follow.str("catalog").orEmpty(),
                    follow.str("key").orEmpty()
                )
            }
        val states =
            source.obj("states")?.entries?.mapNotNull { (id, state) ->
                (state as? JsonObject)?.let {
                    id to
                        StepState(Base64.getDecoder().decode(it.str("bytes").orEmpty()), it.strings("local"), it.strings("fetched"))
                }
            }.orEmpty().toMap()
        return BuildModel(
            follows,
            states,
            source.list("projects").filterIsInstance<JsonObject>().map {
                project(build, it)
            }
        )
    }

    fun project(build: String, source: JsonObject): ProjectWiring =
        ProjectWiring(
            build = build,
            path = source.str("path").orEmpty(),
            dir = shared(source.str("dir").orEmpty()),
            script = source.str("script"),
            scriptHash = source.str("scriptHash") ?: NO_SCRIPT,
            sets = if ("sets" in source) shared(source.strings("sets")) else null,
            synced = Instant.ofEpochMilli(source.long("synced") ?: 0),
            included = source.strings("included"),
            detekt = source.obj("detekt")?.let(::detekt),
            lint = source.obj("lint")?.let(::lint),
            spotless = source.obj("spotless")?.let(::spotless),
            buf = source.obj("buf")?.let(::buf),
            offers = source.lists("offers"),
            classes = source.strings("classes"),
            tasks = source.obj("tasks")?.let { tasks -> tasks.keys.associate { shared(it) to sharedSet(tasks.strings(it)) } }.orEmpty(),
            umbrellas = sharedSet(source.strings("umbrellas")),
        )

    private fun detekt(source: JsonObject): DetektWiring =
        DetektWiring(
            version = source.str("version"),
            plugins = shared(source.strings("plugins")),
            tasks =
            source.list("tasks").filterIsInstance<JsonObject>().map { task ->
                DetektTask(
                    name = shared(task.str("name").orEmpty()),
                    typed = task.bool("typed"),
                    checked = task.bool("checked"),
                    configs = shared(task.strings("configs")),
                    baseline = task.str("baseline")?.let(::shared),
                    buildUponDefaultConfig = task.bool("buildUponDefaultConfig"),
                    jvmTarget = task.str("jvmTarget")?.let(::shared),
                    sources = trees(task, "sources"),
                    patterns = patterns(task),
                )
            },
        )

    private fun lint(source: JsonObject): LintWiring =
        LintWiring(
            agp = source.str("agp")?.let(::shared),
            version = source.str("version")?.let(::shared),
            checks = shared(source.strings("checks")),
            config = source.str("config")?.let(::shared),
            baseline = source.str("baseline")?.let(::shared),
            models = source.strings("models"),
            libraries = source.obj("libraries")?.let { reported -> reported.keys.associateWith(reported::strings) }.orEmpty(),
            variants = source.obj("variants")?.let { reported -> reported.keys.associateWith { shared(reported.strings(it)) } }.orEmpty(),
            groovy = shared(source.strings("groovy")),
        )

    private fun spotless(source: JsonObject): SpotlessWiring =
        SpotlessWiring(
            lib = shared(source.strings("lib")),
            formats =
            source.list("formats").filterIsInstance<JsonObject>().map { format ->
                SpotlessFormat(
                    name = shared(format.str("name").orEmpty()),
                    ending = shared(format.str("ending").orEmpty()),
                    encoding = shared(format.str("encoding").orEmpty()),
                    targets = trees(format, "targets"),
                    excluded = trees(format, "excluded"),
                    steps = format.list("steps").filterIsInstance<JsonObject>().map {
                        SpotlessStep(shared(it.str("name").orEmpty()), shared(it.str("state").orEmpty()))
                    },
                    unable = format.str("unable"),
                )
            },
        )

    private fun buf(source: JsonObject): BufWiring =
        BufWiring(
            dir = shared(source.str("dir").orEmpty()),
            exe = source.str("exe"),
            config = source.str("config"),
            configHash = source.str("configHash"),
            formats = source.bool("format"),
            workspaceFile = source.bool("workspaceFile"),
            modules = source.list("modules").filterIsInstance<JsonObject>().map {
                BufModule(shared(it.str("dir").orEmpty()), shared(it.str("name").orEmpty()), it.bool("linted"))
            },
            workspace = source.str("workspace"),
            unable = source.str("unable"),
        )

    private fun trees(source: JsonObject, key: String): List<Tree> =
        source.list(key).filterIsInstance<JsonObject>().map { Tree(shared(it.str("path").orEmpty()), patterns(it)) }

    private fun patterns(source: JsonObject): Patterns =
        patterns.getOrPut(source.strings("includes") to source.strings("excludes")) {
            Patterns(source.strings("includes"), source.strings("excludes"))
        }

    private fun shared(text: String): String =
        strings.getOrPut(text) { text }

    private fun shared(texts: List<String>): List<String> =
        texts.map(::shared)

    private fun sharedSet(names: List<String>): Set<String> =
        sets.getOrPut(names.sorted()) { names.mapTo(mutableSetOf(), ::shared) }
}

internal class TaskTable(
    projects: Collection<ProjectWiring>,
    states: Collection<StepState>
) {
    val covered: Map<String, Set<String>>
    private val counts = mutableMapOf<String, Int>()
    private val reads: Map<String, List<Tree>>
    private val formatted: Collection<Tree>

    init {
        val umbrellas = projects.flatMapTo(mutableSetOf()) { it.umbrellas }
        val analyzers = mutableMapOf<String, MutableSet<String>>()
        for (project in projects) {
            val unable =
                setOfNotNull(
                    "detekt".takeIf { project.detekt?.alike(typed = false) == false },
                    "detekt-tr".takeIf { project.detekt?.alike(typed = true) == false || project.lint == null },
                )
            for ((name, runs) in project.tasks) {
                if (name !in umbrellas && runs.none(unable::contains)) {
                    counts.merge(name, 1, Int::plus)
                    analyzers.getOrPut(name) { sortedSetOf() } += runs
                }
            }
        }
        covered = analyzers
        val everything = Patterns(emptyList(), emptyList())
        val files = mutableMapOf<String, MutableSet<String>>()
        val unread = mutableMapOf<Pair<String, Patterns>, Tree>()
        val read = mutableMapOf<Pair<String, Patterns>, Tree>()
        val bufSettings = Patterns(BUF_SETTINGS.map { "**/$it" }, emptyList())
        val settings = mutableListOf<Tree>()
        for (project in projects) {
            project.detekt?.let { detekt ->
                files.getOrPut("detekt") { sortedSetOf() } +=
                    detekt.plain.flatMap { it.configs + listOfNotNull(it.baseline) } + detekt.plugins.mapNotNull(::sourceOf)
                files.getOrPut("detekt-tr") { sortedSetOf() } +=
                    detekt.typed.flatMap { it.configs + listOfNotNull(it.baseline) } + detekt.plugins.mapNotNull(::sourceOf)
            }
            project.lint?.let {
                files.getOrPut("lint") { sortedSetOf() } +=
                    listOfNotNull(it.config, it.baseline) + it.checks.mapNotNull(::sourceOf)
            }
            for (format in project.spotless?.formats.orEmpty()) {
                format.targets.forEach { (if (format.unable != null) unread else read).putIfAbsent(it.path to it.patterns, it) }
            }
            project.buf?.let { buf ->
                settings += Tree(buf.dir, bufSettings)
                files.getOrPut(BUF) { sortedSetOf() } += listOfNotNull(buf.config?.takeIf { !it.startsWith('/') })
            }
        }
        files.getOrPut(SPOTLESS) { sortedSetOf() } += states.flatMap { it.local }.map { sourceOf(it) ?: it }
        reads =
            files.mapValues { (analyzer, paths) ->
                paths.map { Tree(it, everything) } +
                    when (analyzer) {
                        SPOTLESS -> unread.values
                        BUF -> settings
                        else -> emptyList()
                    }
            }
        formatted = read.values
    }

    fun common(): List<String> =
        ANALYZERS.flatMap { analyzer ->
            val names = covered.filterValues { analyzer in it }.keys
            val most = names.maxOfOrNull(counts::getValue) ?: 0
            names.filter {
                counts.getValue(it) * 2 >= most
            }.sortedWith(compareBy({ -counts.getValue(it) }, { it.length }, { it })).take(COMMON_PER_ANALYZER)
        }.distinct()

    fun alsoReads(analyzers: Set<String>, files: List<String>): String? {
        val trees = analyzers.flatMap { reads[it].orEmpty() }
        val suffixes = if ("lint" in analyzers) LINT_ALSO_READS else emptyList()
        val others = if (SPOTLESS in analyzers) formatted else emptyList()
        return files.firstOrNull { file ->
            (suffixes.any(file::endsWith) && file.substringAfterLast('/') !in PROJECT_SCRIPTS && !isValues(file)) ||
                trees.any { it.covers(file) } ||
                (!isSource(file) && others.any { it.covers(file) })
        }
    }

    private fun sourceOf(artifact: String): String? =
        artifact.takeIf { it.endsWith(".jar") && "/build/" in it }?.substringBefore("/build/")
}

internal class Wiring(
    val models: List<BuildModel>,
    val unsynced: List<String>,
    private val scriptHash: (String) -> String,
    private val versions: (String) -> Map<String, String>,
    private val modified: (String) -> Instant,
) {
    private val holders = Fresh<String, List<ProjectWiring>>(FRESH)

    val tasks: TaskTable by lazy { TaskTable(models.flatMap { it.latest() }, models.flatMap { it.states.values }) }

    fun detekt(relPath: String, typed: Boolean): Pair<ProjectWiring, DetektTask>? =
        holding(relPath).firstNotNullOfOrNull { project -> project.detekt?.task(relPath, typed)?.let { project to it } }

    fun spotless(relPath: String): Pair<SpotlessWiring, List<SpotlessFormat>>? =
        holding(relPath).firstNotNullOfOrNull { project ->
            project.spotless?.let { spotless -> spotless.formats(relPath).takeIf { it.isNotEmpty() }?.let { spotless to it } }
        }

    fun buf(relPath: String): BufWiring? =
        holding(relPath).firstNotNullOfOrNull { project -> project.buf?.takeIf { it.holder(relPath) != null } }

    fun state(id: String): StepState? =
        models.firstNotNullOfOrNull { it.states[id] }

    /** Returns the nearest synced project whose directory contains [relPath], or null if none does. */
    fun owner(relPath: String): ProjectWiring? =
        holding(relPath).firstOrNull()

    fun outdated(relPath: String, nearest: String?): List<Pair<String, String>> {
        val reasons = unsynced.filter {
            it.isEmpty() || relPath.startsWith("$it/")
        }.map { it to "its build logic has no synced model" }.toMutableList()
        val owner = owner(relPath)
        if (owner != null && owner.scriptHash != hashOf(owner)) {
            reasons += owner.build to "${owner.script ?: owner.dir} changed since it was synced"
        }
        if (owner?.script != null && owner.lint != null) {
            val script = modified(owner.script)
            if (owner.lint.models.any { modified("$it/$MODEL_MARKER").let { written -> written > owner.synced && script > written } }) {
                reasons += owner.build to "${owner.script} was written again after a build made its lint model"
            }
        }
        val set = owner?.let { sourceSet(relPath, it.dir) }
        if (owner?.sets != null && set != null && set !in owner.sets) {
            reasons += owner.build to "${owner.dir}/src/$set was added since it was synced"
        }
        if (owner != null && nearest != null && nearest != owner.dir) {
            val decide = BUILD_SCRIPTS.map { "$nearest/$it" } + SETTINGS.map { if (owner.build.isEmpty()) it else "${owner.build}/$it" }
            if (decide.any { modified(it) > owner.synced }) {
                reasons += owner.build to "$nearest is not synced"
            }
        }
        return reasons.distinctBy { it.first }
    }

    fun at(dir: String): ProjectWiring? =
        models.firstNotNullOfOrNull { current(it, dir) }

    fun version(tool: Tool, synced: String): String =
        models.asSequence().flatMap {
            it.follows
        }.firstOrNull { it.tool == tool.key && it.version == synced }?.let { versions(it.catalog)[it.key] }
            ?: synced

    fun lintVersion(lint: LintWiring): String? =
        lint.version ?: lint.agp?.let { lintVersion(version(Tool.ANDROID_LINT, it)) }

    fun tools(): Set<Pair<Tool, String>> =
        models.flatMap { it.latest() }.flatMapTo(sortedSetOf(compareBy({ it.first }, { it.second }))) { project ->
            listOfNotNull(
                project.detekt?.version?.let { Tool.DETEKT to version(Tool.DETEKT, it) },
                project.lint?.let(::lintVersion)?.let { Tool.ANDROID_LINT to it },
            ) +
                project.detekt?.plugins.orEmpty().mapNotNull(::composeDetektVersion).map {
                    Tool.COMPOSE_DETEKT to
                        version(Tool.COMPOSE_DETEKT, it)
                }
        }

    fun artifacts(): Set<String> =
        (
            models.flatMap { it.latest() }.flatMap { it.detekt?.plugins.orEmpty() + it.lint?.checks.orEmpty() } +
                models.flatMap { it.states.values }.flatMap { it.local }
            )
            .filterTo(sortedSetOf()) { it.endsWith(".jar") && !it.startsWith('/') }

    private fun holding(relPath: String): List<ProjectWiring> =
        holders.get(relPath.substringBeforeLast('/', "")) { start ->
            generateSequence(start) {
                if (it.isEmpty()) null else it.substringBeforeLast('/', "")
            }.flatMap { dir -> models.asSequence().mapNotNull { current(it, dir) } }.toList()
        }

    private fun current(model: BuildModel, dir: String): ProjectWiring? {
        val synced = model.at(dir)
        if (synced.isEmpty()) {
            return null
        }
        return synced.firstOrNull { it.scriptHash == hashOf(it) } ?: synced.first()
    }

    private fun hashOf(project: ProjectWiring): String =
        project.script?.let(scriptHash) ?: NO_SCRIPT
}

internal const val NO_SCRIPT = "none"
internal val BUILD_SCRIPTS = listOf("build.gradle", "build.gradle.kts")
internal val SETTINGS = listOf("settings.gradle", "settings.gradle.kts")

internal val PROJECT_SCRIPTS = BUILD_SCRIPTS + SETTINGS
internal const val SPOTLESS = "spotless"
internal const val BUF = "buf"
private val ANALYZERS = listOf(SPOTLESS, "detekt", "detekt-tr", "lint", BUF)
private const val PROTO = ".proto"

internal val BUF_SETTINGS = listOf("buf.yaml", "buf.work.yaml", "buf.lock")
private const val COMMON_PER_ANALYZER = 4

private val LINT_ALSO_READS = listOf(".java", ".xml", ".toml", ".gradle", ".gradle.kts")

internal fun sourceSet(relPath: String, dir: String): String? =
    relPath.removePrefix(if (dir.isEmpty()) "" else "$dir/").split('/').takeIf { it.size > 2 && it.first() == "src" }?.get(1)

internal const val MODEL_MARKER = "module.xml"
