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

package com.toasttab.entangler.analyzer.detekt

import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.KOTLIN
import com.toasttab.entangler.analyzer.api.Lister
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Synced
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.awaiting
import java.time.temporal.ChronoUnit

internal fun Synced.listing(relPath: String, typed: Boolean): Lister? {
    if (!relPath.endsWith(KOTLIN) && !relPath.endsWith(SCRIPT)) {
        return null
    }
    val lists = nearest(relPath) { project -> project.detekt?.takeIf { it.lists } }
    if (lists == null || detekt(relPath, typed) != null) {
        return null
    }
    return nearest(relPath) { project -> project.detekt?.listing(relPath, typed)?.let { Lister(project, it.name) } }
}

internal fun Host.uncovered(target: Target, wiring: Synced, typed: Boolean): Plan {
    val relPath = target.relPath
    if (!relPath.endsWith(KOTLIN) && !relPath.endsWith(SCRIPT)) {
        return Plan.NotApplicable
    }
    awaiting(target, "whether a detekt task${if (typed) " with type resolution" else ""} reads the file is known once")?.let { return it }
    val listing = wiring.listing(relPath, typed) ?: return Plan.NotApplicable
    val began = listing.project.began
    val there = build.there(target.checkout, relPath, began)
    if (there == true) {
        return Plan.NotApplicable
    }
    val task = listing.project.named(listing.task)
    if (there != null) {
        build.relist(target)
    }
    val failed = build.failedSync(target.checkout, relPath)
    val standing = build.standingSync(target.checkout, relPath)
    val next =
        when {
            there == null -> "The file is not there, so no sync is asked for: check it again once it is, or run $task with Gradle"
            target.read -> "Sync again, or run $task with Gradle"
            standing != null -> "No sync is asked for ($standing): run $task with Gradle"
            failed != null -> "The sync that lists them again $failed: until one goes through, run $task with Gradle"
            else -> "A sync that lists them again was asked for: check again once it has ended, or run $task with Gradle"
        }
    return Plan.Skip(
        "listed",
        "whether $task reads the file is not known here: the sync that began at ${began.truncatedTo(ChronoUnit.SECONDS)} listed the " +
            "files the task reads, and the file is not known to be older than that. $next",
        sync = true
    )
}

private const val SCRIPT = "${KOTLIN}s"
