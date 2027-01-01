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
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Synced
import com.toasttab.entangler.analyzer.api.Target
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

internal fun Host.uncovered(target: Target, wiring: Synced, typed: Boolean): Plan {
    val relPath = target.relPath
    if (!relPath.endsWith(KOTLIN) && !relPath.endsWith(SCRIPT)) {
        return Plan.NotApplicable
    }
    if (build.outdated(target) && build.standingSync(target.checkout, relPath) == null) {
        val reads = "whether a detekt task${if (typed) " with type resolution" else ""} reads the file is known once"
        val failed = build.failedSync(target.checkout, relPath)
        val waits = if (failed == null) ": $reads it is synced again" else ", and the sync of it $failed: $reads a sync goes through"
        return Plan.Skip("sync", "a build script changed since the build was synced$waits", sync = true)
    }
    val (task, began) =
        wiring.nearest(relPath) { project -> project.detekt?.listing(relPath, typed)?.let { project.named(it.name) to project.began } }
            ?: return Plan.NotApplicable
    if (!made(target.checkout.root.resolve(relPath)).plus(STEP).isAfter(began)) {
        return Plan.NotApplicable
    }
    return Plan.Skip(
        "listed",
        "whether $task reads the file is not known here: the sync that began at ${began.truncatedTo(ChronoUnit.SECONDS)} listed the " +
            "files the task reads, and the file is not known to be older than that. Sync again, or run $task with Gradle",
        sync = true
    )
}

private fun made(file: Path): Instant =
    runCatching { Files.readAttributes(file, BasicFileAttributes::class.java).creationTime().toInstant() }.getOrDefault(FAR)

private const val SCRIPT = "${KOTLIN}s"

private val STEP = Duration.ofSeconds(2)
private val FAR = Instant.ofEpochMilli(Long.MAX_VALUE)
