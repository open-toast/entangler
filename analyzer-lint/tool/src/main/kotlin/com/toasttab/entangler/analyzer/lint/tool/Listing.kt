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

package com.toasttab.entangler.analyzer.lint.tool

import com.android.tools.lint.detector.api.Issue

/**
 * A record of which lint checks accessed module files across all runs in one request. Lint's project contains only the file
 * under analysis, so checks that list module files can produce different findings than a build.
 *
 * A check counts as accessing module files if its detector [lists a directory][DirectoryReaders] and the detector or one of
 * its nested classes asks lint's project for its directory or source folders. A check that never asks lists no files and
 * produces the same findings as a build.
 */
class Listing {
    private val watched = mutableMapOf<String, Set<String>>()
    private val failing = mutableSetOf<String>()
    private val went = mutableSetOf<String>()
    private val walker = StackWalker.getInstance()

    /** The sorted IDs of issues whose findings these runs cannot reliably report. */
    val untold: List<String>
        get() = went.flatMap(watched::getValue).sorted()

    /** The IDs in [untold] that fail the build, in sorted order. */
    val unchecked: List<String>
        get() = untold.filter(failing::contains)

    /** Watches the detectors for [issues] that list directories. Issues in [errors] fail the build. */
    fun watch(issues: Collection<Issue>, errors: Collection<Issue>) {
        issues.groupBy({ it.implementation.detectorClass.name }, { it.id }).forEach { (detector, ids) -> watched[detector] = ids.toSet() }
        failing += errors.map { it.id }
    }

    /**
     * Treats all watched detectors as having listed files because lint's project cannot track the skipped [issues]. Issues in
     * [errors] fail the build.
     */
    fun leftOut(issues: Collection<Issue>, errors: Collection<Issue>) {
        watch(issues, errors)
        went += watched.keys
    }

    /** Records which watched detector, if any, is asking lint's project for a directory. */
    fun asked() {
        if (went.size == watched.size) {
            return
        }
        val asking = walker.walk { frames -> frames.map { it.className }.dropWhile { it != PROJECT }.dropWhile { it == PROJECT }.findFirst() }
        went += watched.keys.filter { detector -> asking.filter { it == detector || it.startsWith("$detector$") }.isPresent }
    }
}

private const val PROJECT = "com.android.tools.lint.detector.api.Project"
