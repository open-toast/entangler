package com.toasttab.entangler

import com.toasttab.entangler.engine.Host
import com.toasttab.entangler.engine.Target
import com.toasttab.entangler.workspace.ProjectWiring
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.WiringReader
import com.toasttab.entangler.workspace.Worktree
import kotlinx.serialization.json.JsonObject
import org.gradle.testkit.runner.GradleRunner
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal val KTLINT: String = System.getProperty("entangler.ktlint")

internal const val RULES = "com.example:rules:1.0"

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

internal val ktlintRepository: Path by lazy {
    val repository = Files.createTempDirectory("ktlint-repository").toRealPath()
    val jars = System.getProperty("entangler.ktlintJars").split(File.pathSeparator).map(Path::of)
    val cli = jars.first { it.name == "ktlint-cli-$KTLINT.jar" }
    val others = jars - cli
    others.forEachIndexed { index, jar -> publish(repository, "fetched", "jar$index", "1", jar, emptyList()) }
    publish(repository, "com.pinterest.ktlint", "ktlint-cli", KTLINT, cli, others.indices.map { "fetched:jar$it:1" })
    repository
}

internal class FormattedBuild(
    ruleSet: String
) {
    val root: Path = Files.createTempDirectory("formatted").toRealPath()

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
                maven { url = uri('built') }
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
            }

            configurations.matching { it.name.startsWith('spotless') }.configureEach {
                dependencies.add(project.dependencies.create(files('hooked/rules.jar')))
            }

            tasks.register('analyze') { dependsOn 'detekt', 'spotlessCheck' }
            tasks.register('everything') { dependsOn 'detekt', ':other:prepare' }
            """.trimIndent()
        )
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
        GradleRunner.create()
            .withProjectDir(root.toFile())
            .withPluginClasspath(System.getProperty("entangler.syncPlugins").split(File.pathSeparator).map(::File))
            .withArguments(
                listOf(
                    "-I",
                    System.getProperty("entangler.syncScript"),
                    "entanglerModel",
                    "-Dentangler.out=$reported",
                    "-Dentangler.root=$root",
                    "-q"
                ) +
                    more
            )

    fun rootProject(): ProjectWiring =
        WiringReader().project("", parseObject(reported.resolve("%.json").readText())!!)

    fun otherProject(): ProjectWiring =
        WiringReader().project("", parseObject(reported.resolve("%other.json").readText())!!)

    fun state(id: String): JsonObject =
        parseObject(reported.resolve("states/$id.json").readText())!!
}

internal class FormattedRepository {
    val build = FormattedBuild(RULES)
    val worktree = Worktree(build.root, Repo(build.root))
    val host: Host

    init {
        val root = build.root
        build.sync().build()
        root.resolve("gradlew").writeText(GRADLE_STAND_IN)
        root.resolve("gradlew").toFile().setExecutable(true)
        root.resolve(".gitignore").writeText("reported/\nruns\nbuilt/\n.gradle/\nbuild/\n")
        git(root, listOf("init", "--quiet"))
        git(root, listOf("add", "."))
        git(root, listOf("commit", "--quiet", "-m", "first"))
        val home = Home(Files.createTempDirectory("formatted-home").toRealPath())
        listOf(home.logs, home.scratch).forEach { it.createDirectories() }
        host = hostOver(home, worktree)
    }

    fun linked(): Worktree {
        val linked = Files.createTempDirectory("formatted-linked").toRealPath().resolve("checkout")
        git(build.root, listOf("worktree", "add", "--quiet", "--detach", linked.toString()))
        return Worktree(linked, Repo(build.root))
    }

    fun target(checkout: Worktree, relPath: String, content: String): Target {
        val file = checkout.root.resolve(relPath)
        file.parent.createDirectories()
        file.writeText(content)
        return Target(checkout, relPath, content)
    }
}

internal val formatted: FormattedRepository by lazy { FormattedRepository() }
