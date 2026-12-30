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
 * Returns the compile classpath for the target's source set in its module. Calls [otherwise] with the reason if the classpath is
 * unavailable.
 */
inline fun Host.classpath(target: Target, otherwise: (Plan.Skip) -> Nothing): ModuleClasspath {
    val checkout = target.checkout
    val owner = build.wiring(checkout).owner(target.relPath)
    val module = owner?.dir?.takeIf { it.isNotEmpty() } ?: otherwise(Plan.Skip("module", "not inside a synced Gradle module"))
    val sources = sourcesOf(target.relPath, module)
    val found = build.classpath(checkout, module, sources)
    if (found != null && !build.rescripted(checkout, target.relPath, found.origin)) {
        return found
    }
    val failed = build.failedSync(checkout, target.relPath)
    val rescripted =
        if (failed == null) {
            "a build script changed since the build was synced: what $module/$sources compiles against is known once it is synced again"
        } else {
            "a build script changed since the build was synced, and the sync of it $failed: " +
                "what $module/$sources compiles against is known once a sync goes through"
        }
    val missing =
        when {
            found != null -> rescripted
            owner.compile == null -> "$module does not run Android lint, whose model is where a classpath comes from"
            build.outdated(checkout, target.relPath) -> rescripted
            else -> null
        }
    val writer = owner.compile?.writer(sources)?.let(owner::named)
    val next = writer?.let { "$it writes it" } ?: "the sync named no task that writes one"
    otherwise(
        Plan.Skip(
            "classpath",
            missing ?: "no worktree has built a lint model that covers $module/$sources ($next)",
            listOfNotNull(writer.takeIf { missing == null }),
            sync = missing != null && owner.compile != null,
        )
    )
}

/**
 * Returns true if the target still compiles against [classpath] and all entries exist. Returns false while a build
 * rewrites a module's models and classes. Results compiled against that classpath during the rebuild are unreliable.
 */
fun Host.steady(target: Target, classpath: ModuleClasspath): Boolean {
    if (!classpath.entries.all(files::exists)) {
        return false
    }
    reread(target, classpath)
    return classpath(target) { return false }.stamp == classpath.stamp
}

/** Refreshes the compile classpath for the target's source set in the module identified by [classpath]. */
fun Host.reread(target: Target, classpath: ModuleClasspath) =
    build.reread(target.checkout, classpath.module, sourcesOf(target.relPath, classpath.module))

/**
 * Returns true if the target still compiles against [classpath] for the non-default variant [variant] and all entries exist.
 */
fun Host.steady(target: Target, classpath: ModuleClasspath, variant: String): Boolean {
    if (!classpath.entries.all(files::exists)) {
        return false
    }
    reread(target, classpath)
    return build.classpath(target.checkout, classpath.module, sourcesOf(target.relPath, classpath.module), variant)?.stamp == classpath.stamp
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
 */
class Rewritten(
    val why: String,
    val path: Path?,
    val unsynced: Plan.Skip? = null
) {
    /** Returns a copy with [more] appended to the explanation. */
    fun and(more: String): Rewritten =
        Rewritten("$why, $more", path, unsynced)

    companion object {
        /** Returns a record of the missing classpath with the reason from [skip]. */
        fun without(skip: Plan.Skip): Rewritten =
            Rewritten("the file has no classpath now: ${skip.reason}", null, skip.takeIf { it.sync })
    }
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
        ?: Verdict(Outcome.FAILED, emptyList(), REBUILDING_NOTE, unsettled = true, against = seen.why, watch = seen.path)

/** The verdict from [rebuilding] without details about what changed. */
val REBUILDING = Verdict(Outcome.FAILED, emptyList(), REBUILDING_NOTE, unsettled = true)

private const val REBUILDING_NOTE = "a build was rewriting the classes this file compiles against: check again once the build has ended"
