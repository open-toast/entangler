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
import java.time.Instant

/**
 * Returns a skip plan if Git couldn't list the Gradle builds in [checkout] and no previous listing is available to determine
 * the file's classpath. Returns null otherwise.
 */
fun Host.unlisted(checkout: Checkout): Plan.Skip? =
    if (build.wiring(checkout).unlisted) {
        Plan.Skip("git", "git gave no answer about which Gradle builds the checkout has: check again")
    } else {
        null
    }

/**
 * Returns the compile classpath for the target's source set in its module. Calls [otherwise] with the reason if the classpath is
 * unavailable.
 */
inline fun Host.classpath(target: Target, otherwise: (Plan.Skip) -> Nothing): ModuleClasspath {
    val checkout = target.checkout
    unlisted(checkout)?.let(otherwise)
    val owner = build.wiring(checkout).owner(target.relPath)
    val module = owner?.dir?.takeIf { it.isNotEmpty() } ?: otherwise(Plan.Skip("module", "not inside a synced Gradle module"))
    val sources = sourcesOf(target.relPath, module)
    val found = build.classpath(checkout, module, sources)
    if (found != null && !build.rescripted(checkout, target.relPath, found.origin)) {
        return found
    }
    val rescripted = unsynced(target, module, sources)
    val missing =
        when {
            found != null -> rescripted
            owner.compile == null -> "$module does not run Android lint, whose model is where a classpath comes from"
            build.outdated(target) -> rescripted
            else -> null
        }
    val borrowed = owner.compile?.borrowed(sources)
    val writer = owner.compile?.writer(if (borrowed == true) MAIN_SOURCES else sources)?.let(owner::named)
    otherwise(
        Plan.Skip(
            "classpath",
            missing ?: unmodeled(module, sources, borrowed, writer),
            listOfNotNull(writer.takeIf { missing == null }),
            sync = missing != null && owner.compile != null,
        )
    )
}

/**
 * Returns a message explaining why lint can't analyze [sources] in [module]. If [borrowed] is null, no worktree has built
 * the source set's own model. If true, no worktree has built the main model it uses. If false, the source set has no
 * model and the sync found no matching compile classpath to use with the main model. [writer] names the task that builds
 * the model, if the sync identified one.
 */
fun unmodeled(module: String, sources: String, borrowed: Boolean?, writer: String?): String {
    val next = writer?.let { "$it writes it" } ?: "the sync named no task that writes one"
    return when (borrowed) {
        null -> "no worktree has built a lint model that covers $module/$sources ($next)"

        true ->
            "no worktree has built a lint model that covers $module/$MAIN_SOURCES, which $module/$sources is analyzed with as no " +
                "lint model is written for it ($next)"

        false ->
            "no lint model is written for $module/$sources, and the sync found no compile classpath named for it to analyze it " +
                "with the model of $module/$MAIN_SOURCES"
    }
}

/**
 * Returns a message explaining why the classpath for [target] in source set [sources] of [module] is unknown
 * while the build is out of sync with the checkout.
 */
fun Host.unsynced(target: Target, module: String, sources: String): String =
    unsynced(module, sources, build.failedSync(target.checkout, target.relPath), build.standingSync(target.checkout, target.relPath))

/**
 * Returns the message for a file in [module]'s [sources] source set when the synced build is out of date. Includes the
 * result of the sync if it [failed], or the reason no sync was requested and the sync that left the build in its current
 * [standing].
 */
fun unsynced(module: String, sources: String, failed: String?, standing: String?): String =
    when {
        standing != null -> "what $module/$sources compiles against is not known: $standing"

        failed != null ->
            "a build script changed since the build was synced, and the sync of it $failed: " +
                "what $module/$sources compiles against is known once a sync goes through"

        else -> "a build script changed since the build was synced: what $module/$sources compiles against is known once it is synced again"
    }

/**
 * Requests a sync and returns a skip plan when no synced task for the analyzer covers the file and its build is stale. The plan
 * reports any sync failure. Returns null if the build is current or a sync already read the current checkout and left the build
 * unchanged.
 *
 * @param known Message prefix describing what the next sync will establish, ending before the sync clause, as in `whether a detekt
 *     task reads the file is known once`.
 */
fun Host.awaiting(target: Target, known: String): Plan.Skip? {
    if (!build.outdated(target) || build.standingSync(target.checkout, target.relPath) != null) {
        return null
    }
    val failed = build.failedSync(target.checkout, target.relPath)
    val waits = if (failed == null) ": $known it is synced again" else ", and the sync of it $failed: $known a sync goes through"
    return Plan.Skip("sync", "a build script changed since the build was synced$waits", sync = true)
}

/**
 * The result of [Host.tasked] for a target whose Kotlin compile task was read during sync.
 *
 * @property classpath the task's classpath, or null if unavailable
 * @property skip why the classpath is unavailable, or null if available
 * @property rewriting evidence that a build is rewriting a jar on the classpath, if that's why the classpath is
 *     unavailable. Retry the target as [rebuilding] specifies.
 */
class Tasked(
    val classpath: ModuleClasspath?,
    val skip: Plan.Skip?,
    val rewriting: Rewritten? = null,
)

/**
 * The classpath information an analyzer uses to check a target after sync.
 *
 * @property tasked the result of [Host.tasked] for the selected compile task, or null if the analyzer uses the lint
 *     model's classpath
 * @property note the task whose check this one replaces, or null if there is no substitution
 */
class Against(
    val tasked: Tasked?,
    val note: String?,
)

/**
 * Returns the classpath recorded during sync for the Kotlin compile task [named], or the first task by name that compiles
 * the target if none was specified. No lint model is needed. Returns null if the sync recorded no classpath for that task.
 * No other task can substitute for [named].
 *
 * Returns a skip reason if the synced build is out of date or a required jar is missing. Treats a missing jar in the
 * checkout as a rebuild in progress if it existed on the previous read. Rereads the classpath so a jar that's still missing
 * on the next check counts as unbuilt. While a Gradle build is running in the checkout, any missing checkout jar counts as a
 * rebuild in progress.
 */
fun Host.tasked(target: Target, named: String? = null): Tasked? {
    val checkout = target.checkout
    val owner = build.wiring(checkout).owner(target.relPath)?.takeIf { it.dir.isNotEmpty() } ?: return null
    val module = owner.dir
    val read = owner.compiling(target.relPath)
    val task = (if (named == null) read.firstOrNull() else named.takeIf(read::contains)) ?: return null
    val sources = sourcesOf(target.relPath, module)
    if (build.outdated(target)) {
        return Tasked(null, Plan.Skip("classpath", unsynced(target, module, sources), sync = true))
    }
    val found = build.compiled(checkout, module, task) ?: return null
    val gone =
        found.entries.firstOrNull { !files.exists(it) && (!it.startsWith(checkout.root) || it.toString().endsWith(JAR)) }
            ?: return Tasked(found, null)
    if (!gone.startsWith(checkout.root)) {
        return Tasked(null, Plan.Skip("classpath", "$gone is gone, which $module/$sources compiles against: sync again", sync = true))
    }
    val jar = checkout.root.relativize(gone).toString()
    val generates = build.wiring(checkout).owner(jar)?.let { project -> project.compile?.resources?.get(jar)?.let { project.named(it.task) } }
    val builder = generates?.let { "$it generates it" } ?: "${owner.named(task)} builds what it compiles against"
    val reason = "not built here: $jar, which $module/$sources compiles against ($builder)"
    val skip = Plan.Skip("classpath", reason, listOf(generates ?: owner.named(task)))
    if (gone !in found.absent || gone in found.vanished) {
        reread(target, found)
        return Tasked(null, skip, Rewritten("$jar is gone, which was there when what the file compiles against was last read", gone))
    }
    if (build.building(checkout)) {
        return Tasked(null, skip, Rewritten("$jar is not there, and a Gradle build is running in the checkout", gone))
    }
    return Tasked(null, skip)
}

/**
 * Returns the target's classpath from [tasked]. If the sync recorded no task classpath, falls back to [classpath].
 * Calls [otherwise] with the reason if no classpath is available.
 */
inline fun Host.compiled(target: Target, otherwise: (Plan.Skip) -> Nothing): ModuleClasspath =
    compiled(target, tasked(target), otherwise)

/** Returns the target's classpath using the result of [tasked]. Calls [otherwise] with the reason if no classpath is available. */
inline fun Host.compiled(target: Target, tasked: Tasked?, otherwise: (Plan.Skip) -> Nothing): ModuleClasspath {
    if (tasked == null) {
        return classpath(target, otherwise)
    }
    return tasked.classpath ?: otherwise(checkNotNull(tasked.skip))
}

/** Rereads the target's classpath from the same source as [classpath], either a compile task or a lint model. */
inline fun Host.again(target: Target, classpath: ModuleClasspath, otherwise: (Plan.Skip) -> Nothing): ModuleClasspath =
    if (classpath.task == null) classpath(target, otherwise) else compiled(target, tasked(target, classpath.task), otherwise)

/**
 * Returns true if the target still compiles against [classpath] and all entries exist. Returns false while a build
 * rewrites a module's models and classes. Results compiled against that classpath during the rebuild are unreliable.
 */
fun Host.steady(target: Target, classpath: ModuleClasspath): Boolean {
    if (!classpath.entries.all(files::exists)) {
        return false
    }
    reread(target, classpath)
    return again(target, classpath) { return false }.stamp == classpath.stamp
}

/** Refreshes the compile classpath for the target's source set in the module identified by [classpath]. */
fun Host.reread(target: Target, classpath: ModuleClasspath) =
    build.reread(target.checkout, classpath.module, sourcesOf(target.relPath, classpath.module), classpath.task)

/**
 * Returns true if the target still compiles against [classpath] for the non-default variant [variant] and all entries exist.
 */
fun Host.steady(target: Target, classpath: ModuleClasspath, variant: String): Boolean {
    if (!classpath.entries.all(files::exists)) {
        return false
    }
    reread(target, classpath)
    val now =
        classpath.task?.let { build.compiled(target.checkout, classpath.module, it) }
            ?: build.classpath(target.checkout, classpath.module, sourcesOf(target.relPath, classpath.module), variant)
    return now?.stamp == classpath.stamp
}

/**
 * Returns one classpath per variant that commands in this checkout have requested lint for. If no variants have been
 * requested, returns the single classpath from [classpath].
 */
inline fun Host.classpaths(target: Target, otherwise: (Plan.Skip) -> Nothing): List<ModuleClasspath> {
    val usual = classpath(target, otherwise)
    return build.asked(target.checkout, usual.module, sourcesOf(target.relPath, usual.module)).ifEmpty { listOf(usual) }
}

/**
 * Evidence that a build changed the classpath during analysis.
 *
 * @property why Details for the event log, including what failed and whether a class directory changed, an entry
 *     disappeared or the classpath changed.
 * @property path The class directory that changed or the entry that disappeared, or null if neither was observed.
 * @property unsynced The reason the file needs a build sync to restore its classpath, or null if a rebuild caused the
 *     change or no sync is needed.
 * @property settles The earliest time to replan if analysis was skipped because [path] changed too recently to trust the
 *     listing, or null otherwise.
 */
class Rewritten(
    val why: String,
    val path: Path?,
    val unsynced: Plan.Skip? = null,
    val settles: Instant? = null,
) {
    /** Returns a copy with [more] appended to the explanation. */
    fun and(more: String): Rewritten =
        Rewritten("$why, $more", path, unsynced, settles)

    companion object {
        /** Returns a record of the missing classpath with the reason from [skip]. */
        fun without(skip: Plan.Skip): Rewritten =
            Rewritten("the file has no classpath now: ${skip.reason}", null, skip.takeIf { it.sync })
    }
}

/**
 * A session can read a newer version of [entry] than the listing shows and cache its result under the older version's
 * key.
 */
fun unsettled(entry: Path, settles: Instant?): Plan =
    Plan.Run("unsettled|$entry", null) {
        rebuilding(Rewritten("$entry was changed less than two seconds before it was listed", entry, settles = settles))
    }

/**
 * Returns a verdict with no findings when a build changes the classpath during analysis. Check the file again after the
 * build. The agent gets the same message regardless of what was [seen].
 *
 * If the build needs another sync, returns the same skip reason a new plan would give. The classpath is stale until the
 * build is synced with the checkout.
 */
fun rebuilding(seen: Rewritten): Verdict =
    seen.unsynced?.let { Verdict(Outcome.SKIPPED, emptyList(), it.reason, tasks = it.tasks, sync = it.sync) }
        ?: Verdict(
            Outcome.FAILED,
            emptyList(),
            REBUILDING_NOTE,
            unsettled = true,
            against = seen.why,
            watch = seen.path,
            settles = seen.settles,
        )

/** The verdict from [rebuilding] without details about what changed. */
val REBUILDING = Verdict(Outcome.FAILED, emptyList(), REBUILDING_NOTE, unsettled = true)

private const val REBUILDING_NOTE = "a build was rewriting the classes this file compiles against: check again once the build has ended"

private const val JAR = ".jar"
