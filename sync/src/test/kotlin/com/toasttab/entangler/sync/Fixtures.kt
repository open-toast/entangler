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

package com.toasttab.entangler.sync

import groovy.json.JsonSlurper
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.nio.file.Files

internal class Checkout {
    val root: File = Files.createTempDirectory("sync").toRealPath().toFile()
    val project: Project = ProjectBuilder.builder().withProjectDir(root).withName("fixture").build()

    fun child(name: String): Project =
        ProjectBuilder.builder().withParent(project).withProjectDir(File(root, name).also { it.mkdirs() }).withName(name).build()

    fun reader(project: Project = this.project): ProjectReader =
        ProjectReader(project, root.path)

    fun reported(project: Project = this.project): Map<String, Any?> =
        parsed(reader(project).read().project)

    fun file(path: String, text: String = ""): File =
        File(root, path).also {
            it.parentFile.mkdirs()
            it.writeText(text)
        }
}

@Suppress("UNCHECKED_CAST")
internal fun parsed(json: String): Map<String, Any?> =
    JsonSlurper().parseText(json) as Map<String, Any?>

@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any?>.at(key: String): Map<String, Any?> =
    getValue(key) as Map<String, Any?>

@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any?>.all(key: String): List<Map<String, Any?>> =
    getValue(key) as List<Map<String, Any?>>
