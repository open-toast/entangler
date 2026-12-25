package com.toasttab.entangler.workspace

import com.toasttab.entangler.FRESH_MILLIS
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.bool
import com.toasttab.entangler.list
import com.toasttab.entangler.lists
import com.toasttab.entangler.long
import com.toasttab.entangler.obj
import com.toasttab.entangler.sha256
import com.toasttab.entangler.str
import com.toasttab.entangler.strings
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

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
}

internal class LintWiring(
    val agp: String?,
    val version: String?,
    val checks: List<String>,
    val config: String?,
    val baseline: String?,
    val models: List<String>
)

internal class KtlintWiring(
    val version: String,
    val rules: List<String>,
    val editorConfig: String?,
    val overrides: Map<String, String?>,
    private val targets: List<Tree>,
    private val excluded: List<Tree>,
    val others: List<Tree>,
) {
    val overridesKey: String = if (overrides.isEmpty()) "" else sha256(overrides.toSortedMap().toString()).take(KEY_LENGTH)

    fun covers(relPath: String): Boolean =
        targets.any { it.covers(relPath) } && excluded.none { it.covers(relPath) }
}

internal class ProjectWiring(
    val build: String,
    val path: String,
    val dir: String,
    val script: String?,
    val scriptHash: String,
    val synced: Long,
    val included: List<String>,
    val detekt: DetektWiring?,
    val lint: LintWiring?,
    val ktlint: KtlintWiring?,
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
    val build: String,
    val logic: String,
    val follows: List<Follow>,
    entries: List<ProjectWiring>
) {
    private val byDir: Map<String, List<ProjectWiring>> = entries.sortedByDescending { it.synced }.groupBy { it.dir }
    val synced: Long = entries.maxOfOrNull { it.synced } ?: 0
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

    fun build(source: JsonObject): BuildModel {
        val build = source.str("build").orEmpty()
        val follows =
            source.list("follows").filterIsInstance<JsonObject>().mapNotNull { follow ->
                Follow(
                    follow.str("tool") ?: return@mapNotNull null,
                    follow.str("version").orEmpty(),
                    follow.str("catalog").orEmpty(),
                    follow.str("key").orEmpty()
                )
            }
        return BuildModel(
            build,
            source.str("logic").orEmpty(),
            follows,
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
            synced = source.long("synced") ?: 0,
            included = source.strings("included"),
            detekt = source.obj("detekt")?.let(::detekt),
            lint = source.obj("lint")?.let(::lint),
            ktlint = source.obj("ktlint")?.let(::ktlint),
            offers = source.lists("offers"),
            classes = source.strings("classes"),
            tasks = source.obj("tasks")?.entries?.associate { (name, analyzers) ->
                shared(name) to sharedSet(names(analyzers as? JsonArray))
            }.orEmpty(),
            umbrellas = source.obj("umbrellas")?.keys?.let { sharedSet(it.toList()) }.orEmpty(),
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
        )

    private fun ktlint(source: JsonObject): KtlintWiring =
        KtlintWiring(
            version = shared(source.str("version").orEmpty()),
            rules = shared(source.strings("rules")),
            editorConfig = source.str("editorConfig")?.let(::shared),
            overrides = source.obj("overrides")?.entries?.associate { (name, value) ->
                shared(name) to
                    (value as? JsonPrimitive)?.contentOrNull?.let(::shared)
            }.orEmpty(),
            targets = trees(source, "targets"),
            excluded = trees(source, "excluded"),
            others = trees(source, "others"),
        )

    private fun trees(source: JsonObject, key: String): List<Tree> =
        source.list(key).filterIsInstance<JsonObject>().map { Tree(shared(it.str("path").orEmpty()), patterns(it)) }

    private fun patterns(source: JsonObject): Patterns =
        patterns.getOrPut(source.strings("includes") to source.strings("excludes")) {
            Patterns(source.strings("includes"), source.strings("excludes"))
        }

    private fun names(source: JsonArray?): List<String> =
        source.orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

    private fun shared(text: String): String =
        strings.getOrPut(text) { text }

    private fun shared(texts: List<String>): List<String> =
        texts.map(::shared)

    private fun sharedSet(names: List<String>): Set<String> =
        sets.getOrPut(names.sorted()) { names.mapTo(mutableSetOf(), ::shared) }
}

internal class TaskTable(
    projects: Collection<ProjectWiring>
) {
    val covered: Map<String, Set<String>>
    private val counts = mutableMapOf<String, Int>()
    private val reads: Map<String, List<Tree>>

    init {
        val umbrellas = projects.flatMapTo(mutableSetOf()) { it.umbrellas }
        val analyzers = mutableMapOf<String, MutableSet<String>>()
        for (project in projects) {
            for ((name, runs) in project.tasks) {
                if (name !in umbrellas) {
                    counts.merge(name, 1, Int::plus)
                    analyzers.getOrPut(name) { sortedSetOf() } += runs
                }
            }
        }
        covered = analyzers
        val everything = Patterns(emptyList(), emptyList())
        val files = mutableMapOf<String, MutableSet<String>>()
        val formats = mutableMapOf<Pair<String, Patterns>, Tree>()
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
            project.ktlint?.let { ktlint ->
                files.getOrPut("ktlint") { sortedSetOf() } += ktlint.rules.mapNotNull(::sourceOf)
                for (other in ktlint.others) {
                    formats.putIfAbsent(other.path to other.patterns, other)
                }
            }
        }
        reads =
            files.mapValues { (analyzer, paths) ->
                paths.map { Tree(it, everything) } + if (analyzer ==
                    "ktlint"
                ) {
                    formats.values
                } else {
                    emptyList()
                }
            }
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
        return files.firstOrNull { file -> suffixes.any(file::endsWith) || trees.any { it.covers(file) } }
    }

    private fun sourceOf(artifact: String): String? =
        artifact.takeIf { it.endsWith(".jar") && "/build/" in it }?.substringBefore("/build/")
}

internal class Wiring(
    val models: List<BuildModel>,
    val unsynced: List<String>,
    private val scriptHash: (String) -> String,
    private val versions: (String) -> Map<String, String>,
) {
    private val holders = Fresh<String, List<ProjectWiring>>(FRESH_MILLIS)

    val tasks: TaskTable by lazy { TaskTable(models.flatMap { it.latest() }) }

    fun detekt(relPath: String, typed: Boolean): Pair<ProjectWiring, DetektTask>? =
        holding(relPath).firstNotNullOfOrNull { project -> project.detekt?.task(relPath, typed)?.let { project to it } }

    fun ktlint(relPath: String): KtlintWiring? =
        holding(relPath).firstNotNullOfOrNull { project -> project.ktlint?.takeIf { it.covers(relPath) } }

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
        if (owner != null && nearest != null && nearest != owner.dir) {
            reasons += owner.build to "$nearest is not synced"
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

    fun tools(): Set<Pair<Tool, String>> =
        models.flatMap { it.latest() }.flatMapTo(sortedSetOf(compareBy({ it.first }, { it.second }))) { project ->
            listOfNotNull(
                project.detekt?.version?.let { Tool.DETEKT to it },
                project.ktlint?.let { Tool.KTLINT to it.version },
                project.lint?.let { lint -> (lint.version ?: lint.agp?.let(::lintVersion))?.let { Tool.ANDROID_LINT to it } },
            ) + project.detekt?.plugins.orEmpty().mapNotNull { plugin -> Tool.COMPOSE_DETEKT.version(plugin)?.let { Tool.COMPOSE_DETEKT to it } }
        }

    fun artifacts(): Set<String> =
        models.flatMap { it.latest() }.flatMapTo(sortedSetOf()) { project ->
            (project.detekt?.plugins.orEmpty() + project.lint?.checks.orEmpty() + project.ktlint?.rules.orEmpty()).filter {
                it.endsWith(".jar") &&
                    !it.startsWith('/')
            }
        }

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
private const val KEY_LENGTH = 16
private val ANALYZERS = listOf("ktlint", "detekt", "detekt-tr", "lint")
private const val COMMON_PER_ANALYZER = 4

private val LINT_ALSO_READS = listOf(".xml", ".toml", ".gradle", ".gradle.kts")
