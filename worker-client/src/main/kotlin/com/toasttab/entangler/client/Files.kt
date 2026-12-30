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

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/** Copies [from] and its contents to [to], preserving file attributes and skipping files and directories whose names are in [skipping]. */
fun copyTree(from: Path, to: Path, skipping: Set<String> = emptySet()) {
    if (from.isDirectory()) {
        to.createDirectories()
        from.listDirectoryEntries().filterNot { it.name in skipping }.forEach { copyTree(it, to.resolve(it.name), skipping) }
    } else {
        Files.copy(from, to, StandardCopyOption.COPY_ATTRIBUTES)
    }
}

/** Deletes [directory] and its contents if it exists. */
@OptIn(ExperimentalPathApi::class)
fun deleteTree(directory: Path) {
    directory.deleteRecursively()
}

/**
 * Returns the Android SDK path specified by [environment], or Android Studio's default SDK path under the user's [home]
 * if none is specified.
 */
fun androidSdk(environment: Map<String, String>, home: String): String =
    listOf("ANDROID_HOME", "ANDROID_SDK_ROOT").firstNotNullOfOrNull { name -> environment[name]?.takeIf { it.isNotEmpty() } }
        ?: "$home/Library/Android/sdk"
