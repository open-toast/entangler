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

package com.toasttab.entangler

import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.engine.AnalyzerHost
import com.toasttab.entangler.workspace.ProjectReport
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.WiringReader
import com.toasttab.entangler.workspace.Worktree
import kotlinx.serialization.json.JsonObject
import org.gradle.testkit.runner.GradleRunner
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.jar.JarOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal val KTLINT: String = System.getProperty("entangler.ktlint")

internal const val RULES = "com.example:rules:1.0"

internal const val HEADER = "# Copyright (c) \$YEAR Example\n"

internal const val CONFIGURED = "configured the fixture"

internal fun publish(
    repository: Path,
    group: String,
    name: String,
    version: String,
    artifact: Path?,
    needs: List<String>,
    file: String = "$name-$version.jar"
) {
    val directory = repository.resolve("${group.replace('.', '/')}/$name/$version").createDirectories()
    val needed =
        needs.joinToString("") { coordinate ->
            val (neededGroup, neededName, neededVersion) = coordinate.split(':')
            "\n    <dependency><groupId>$neededGroup</groupId><artifactId>$neededName</artifactId><version>$neededVersion</version></dependency>"
        }
    directory.resolve("$name-$version.pom").writeText(
        """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>$group</groupId>
  <artifactId>$name</artifactId>
  <version>$version</version>
  <dependencies>$needed
  </dependencies>
</project>
"""
    )
    val published = directory.resolve(file)
    if (artifact == null) {
        JarOutputStream(published.outputStream()).close()
    } else {
        Files.createSymbolicLink(published, artifact)
    }
}

private fun ktlintRepositoryAt(directory: Path): Path {
    val repository = directory.createDirectories().toRealPath()
    val jars = System.getProperty("entangler.ktlintJars").split(File.pathSeparator).map(Path::of)
    val cli = jars.first { it.name == "ktlint-cli-$KTLINT.jar" }
    val others = jars - cli
    others.forEachIndexed { index, jar -> publish(repository, "fetched", "jar$index", "1", jar, emptyList()) }
    publish(repository, "com.pinterest.ktlint", "ktlint-cli", KTLINT, cli, others.indices.map { "fetched:jar$it:1" })
    return repository
}

internal val DETEKT_VERSION: String = System.getProperty("entangler.detekt")

private fun detektRepositoryAt(directory: Path): Path {
    val repository = directory.createDirectories().toRealPath()
    val jars = System.getProperty("entangler.detektJars").split(File.pathSeparator).map(Path::of)
    val cli = jars.first { it.name == "detekt-cli-$DETEKT_VERSION.jar" }
    val others = jars - cli
    others.forEachIndexed { index, jar -> publish(repository, "fetched.detekt", "jar$index", "1", jar, emptyList()) }
    publish(repository, "dev.detekt", "detekt-cli", DETEKT_VERSION, cli, others.indices.map { "fetched.detekt:jar$it:1" })
    return repository
}

internal class FormattedBuild(
    directory: Path,
    ruleSet: String,
    elsewhere: String? = null,
    more: String = ""
) {
    val base: Path = directory.createDirectories().toRealPath()

    val ktlintRepository: Path = ktlintRepositoryAt(base.resolve("ktlint-repository"))

    val detektRepository: Path = detektRepositoryAt(base.resolve("detekt-repository"))

    val root: Path = base.resolve("formatted").createDirectories()

    val reported: Path = root.resolve("reported")

    init {
        root.resolve("settings.gradle").writeText("rootProject.name = 'fixture'\ninclude 'other'\n")
        root.resolve("build.gradle").writeText(
            """
            plugins {
                id 'org.jetbrains.kotlin.jvm'
                id 'dev.detekt'
                id 'com.diffplug.spotless'
            }

            repositories {
                maven { url = uri('$ktlintRepository') }
                maven { url = uri('$detektRepository') }
                maven { url = uri('built') }
                ${elsewhere?.let { "maven { url = uri('$it'); allowInsecureProtocol = true }" }.orEmpty()}
            }

            spotless {
                kotlin {
                    target 'src/**/*.kt'
                    ktlint('$KTLINT').editorConfigOverride(['max_line_length': 40]).customRuleSets(['$ruleSet'])
                }
                format 'notes', {
                    target 'notes/*.txt'
                    trimTrailingWhitespace()
                    endWithNewline()
                }
                format 'licensed', {
                    target 'licensed/*.txt'
                    licenseHeaderFile(file('header.txt'), '[a-z]')
                }
            }

            configurations.matching { it.name.startsWith('spotless') }.configureEach {
                dependencies.add(project.dependencies.create(files('hooked/rules.jar')))
            }

            println '$CONFIGURED'

            tasks.register('analyze') { dependsOn 'detekt', 'spotlessCheck' }
            tasks.register('everything') { dependsOn 'detekt', ':other:prepare' }
            """.trimIndent() + more
        )
        root.resolve("header.txt").writeText(HEADER)
        root.resolve(".editorconfig").writeText("root = true\n\n[*.kt]\nktlint_standard_filename = disabled\n")
        root.resolve("other").createDirectories().resolve("build.gradle").writeText(
            """
            plugins {
                id 'com.diffplug.spotless'
            }

            spotless {
                format 'lists', {
                    target '*.list'
                    endWithNewline()
                }
            }

            tasks.register('prepare')
            """.trimIndent()
        )
        root.resolve("src/main/kotlin").createDirectories().resolve("A.kt").writeText("class A\n")
        publish(root.resolve("built"), "com.example", "rules", "1.0", null, emptyList())
    }

    fun sync(vararg more: String): GradleRunner =
        syncOf(root, reported, *more)

    fun reportedFiles(): Map<String, String> =
        reportedFiles("not kept")

    fun reportedFiles(printed: String): Map<String, String> =
        reportedFiles(printed, reported)

    fun reportedFiles(printed: String, reported: Path): Map<String, String> =
        try {
            Files.walk(reported).use { files ->
                files.filter(Files::isRegularFile).toList().associate { reported.relativize(it).toString() to it.readText() }
            }
        } catch (failure: NoSuchFileException) {
            val held = runCatching { Files.walk(root).use { files -> files.map { root.relativize(it).toString() }.sorted().toList() } }
            throw AssertionError(
                "${failure.file} is not there after the sync. $root holds ${held.getOrNull()}. Gradle printed: $printed",
                failure
            )
        }

    fun rootProject(): ProjectWiring =
        WiringReader(builtIn.parsers).project("", ProjectReport.of(parseObject(reported.resolve("%.json").readText())!!))

    fun otherProject(): ProjectWiring =
        WiringReader(builtIn.parsers).project("", ProjectReport.of(parseObject(reported.resolve("%other.json").readText())!!))

    fun state(id: String): JsonObject =
        parseObject(reported.resolve("shared/spotless/$id.json").readText())!!
}

internal class FormattedRepository(
    val build: FormattedBuild,
    tagged: String? = null,
    vararg ignored: String
) {
    val worktree = Worktree(SPANS, build.root, Repo(build.root, Unwatched))
    val host: AnalyzerHost

    init {
        if (tagged == null) {
            build.sync().build()
            commitSynced(build.root, "built/", *ignored)
        } else {
            commitSynced(build.root, "built/", *ignored)
            git(build.root, listOf("tag", tagged))
            build.sync().build()
        }
        host = hostOf(build.base, worktree)
    }

    fun linked(directory: Path): Worktree =
        linkedTo(directory, build.root)

    fun target(checkout: Worktree, relPath: String, content: String): Target {
        val file = checkout.root.resolve(relPath)
        file.parent.createDirectories()
        file.writeText(content)
        return Target(checkout, relPath, content)
    }
}
