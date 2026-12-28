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

package com.toasttab.entangler.client

import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Returns the path to the to-do app's Android SDK found by [androidSdk]. Exits if the path isn't a directory. */
fun todoSdk(environment: Map<String, String>, home: String): String {
    val sdk = androidSdk(environment, home)
    if (!Path.of(sdk).isDirectory()) {
        throw refusal("the to-do app is an Android app: set ANDROID_HOME to an Android SDK")
    }
    return sdk
}

/**
 * Creates a Git repository at [repository] from the to-do app at [fixture], excluding build artifacts. Checks out `main` and
 * sets it as the default branch. Writes the Android SDK path [sdk] to `local.properties`. The [git] callback runs Git in the
 * new repository with the supplied arguments.
 */
fun todoRepository(fixture: Path, repository: Path, sdk: String, git: (List<String>) -> Unit) {
    deleteTree(repository)
    copyTree(fixture, repository, UNCOPIED)
    repository.resolve("local.properties").writeText("sdk.dir=$sdk\n")
    git(listOf("init", "--quiet", "--initial-branch", "main"))
    git(listOf("add", "--all"))
    git(listOf("commit", "--quiet", "--message", "The to-do app"))
    git(listOf("update-ref", "refs/remotes/origin/main", "HEAD"))
    git(listOf("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main"))
}

/**
 * Runs [make] to create [made] from the to-do app at [fixture], then records the source state in [stamp] on success. Skips
 * both steps when [made] exists and the stamp matches the current sources, ignoring build artifacts. Returns whether [make]
 * ran.
 */
fun remade(fixture: Path, stamp: Path, made: Path, make: () -> Unit): Boolean {
    val wanted = hash(fixture, UNCOPIED)
    if (made.exists() && stamp.exists() && stamp.readText() == wanted) {
        return false
    }
    make()
    stamp.writeText(wanted)
    return true
}

/**
 * Returns the hexadecimal SHA-256 hash of the relative paths and contents of all files under [directory]. Skips files and
 * directories named in [skipping], including entire directory trees.
 */
fun hash(directory: Path, skipping: Set<String> = emptySet()): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (parent in directories(directory, skipping).sortedBy { it.toString() }) {
        for (file in parent.listDirectoryEntries().filterNot { it.isDirectory() || it.name in skipping }.sortedBy { it.name }) {
            digest.update(directory.relativize(file).toString().toByteArray())
            digest.update(file.readBytes())
        }
    }
    return HexFormat.of().formatHex(digest.digest())
}

private fun directories(directory: Path, skipping: Set<String>): List<Path> =
    listOf(directory) +
        directory
            .listDirectoryEntries()
            .filter { it.isDirectory(LinkOption.NOFOLLOW_LINKS) && it.name !in skipping }
            .flatMap { directories(it, skipping) }

/** The Gradle command prefix for printing only task output. */
val GRADLE = listOf("./gradlew", "--console=plain", "-q")

private val UNCOPIED = setOf("build", ".gradle", ".kotlin", "local.properties")
