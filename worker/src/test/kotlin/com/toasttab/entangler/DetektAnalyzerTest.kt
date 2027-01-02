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

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.Build
import com.toasttab.entangler.analyzer.api.Checkout
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.detekt.DetektAnalyzer
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.engine.Loaders
import com.toasttab.entangler.workspace.Wirings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createDirectories
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private const val ROOT_PROJECT = """{"path": ":", "dir": "", "script": "build.gradle"}"""
private const val SOURCE = "app/src/main/kotlin/A.kt"

private const val RULE_JAR = "rules/build/libs/rules.jar"

private fun app(cli: Path, configs: String, resolved: String = """"classpath": ["$cli"]"""): String =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle", "sections": {"detekt": {"version": "2.0.0", "plugins": [], $resolved, "tasks": [
        {"name": "detekt", "typed": false, "checked": true, "configs": [$configs], "sources": [{"path": "app/src/main/kotlin"}]}
    ]}}}"""

private fun scripts(cli: Path, source: String): String =
    """{"path": ":", "dir": "", "script": "build.gradle", "sections": {"detekt": {"version": "2.0.0", "plugins": [], "classpath": ["$cli"], "tasks": [
        {"name": "detekt", "typed": false, "checked": false, "configs": [], "sources": [$source],
         "includes": ["**/*.kt", "**/*.kts"], "excludes": ["**/*.draft.kts"]}
    ]}}}"""

private const val NAMED = """{"path": "settings.gradle.kts"}"""
private const val LISTED = """{"path": "settings.gradle.kts", "listed": true}"""

class DetektAnalyzerTest(
    @param:TempDir private val temporary: Path
) {
    private val fetched: Path = temporary.resolve("fetched").createDirectories().toRealPath()
    private val cli = fetched.resolve("detekt-cli-2.0.0.jar").also { it.writeText("") }

    private fun plan(
        name: String,
        configs: String,
        present: List<String>,
        resolved: String = """"classpath": ["$cli"]""",
        rootProject: String = ROOT_PROJECT,
        jars: Map<String, Boolean> = emptyMap(),
    ): Plan {
        val engine = SyncedEngine(temporary.resolve(name), rootProject, app(cli, configs, resolved))
        present.forEach { engine.synced.main.resolve(it).also { file -> file.parent.createDirectories() }.writeText("") }
        jars.forEach { (jar, whole) ->
            val built = jarOf(engine.synced.main.resolve(jar).also { it.parent.createDirectories() }, "a rule")
            if (!whole) {
                built.writeBytes(built.readBytes().let { it.copyOf(it.size / 2) })
            }
        }
        val tools = Loaders(DetektSettings::class.java)
        return DetektAnalyzer(false, engine.host, tools).plan(engine.target(SOURCE, "class A\n"))
    }

    private fun planned(name: String, rootProject: String, began: Instant, written: List<String>, files: List<String>): List<String> {
        val synced = SyncedRepository(temporary.resolve(name))
        synced.report(synced.main, rootProject, app(cli, ""), emptyMap())
        val host = hostOver(synced.home, synced.worktree, SyncedOnce(), syncing = { began })
        val analyzer = DetektAnalyzer(false, host, Loaders(DetektSettings::class.java))
        written.forEach { file -> synced.main.resolve(file).also { it.parent.createDirectories() }.writeText("") }
        return files.map { file ->
            val plan = analyzer.plan(Target(synced.worktree, file, ""))
            (plan as? Plan.Skip)?.reason?.replace(Regex("""\d{4}-[\d:T-]+Z"""), "<then>") ?: plan.toString()
        }
    }

    @Test
    fun `names the task when skipping a script created after sync began and leaves older scripts uncovered`() {
        val unknown =
            "whether :detekt reads the file is not known here: the sync that began at <then> listed the files the task reads, and " +
                "the file is not known to be older than that. "
        val asked = unknown + "A sync that lists them again was asked for: check again once it has ended, or run :detekt with Gradle"
        val absent = unknown + "The file is not there, so no sync is asked for: check it again once it is, or run :detekt with Gradle"
        val made = "tools/made.settings.gradle.kts"
        val proposed = "tools/proposed.settings.gradle.kts"

        val before = planned("before", scripts(cli, LISTED), Instant.now(), listOf(made), listOf(made, proposed))
        val after = planned("after", scripts(cli, LISTED), Instant.now() + Duration.ofDays(1), listOf(made), listOf(made, proposed))

        assertThat(before).containsExactly(asked, absent).inOrder()
        assertThat(after).containsExactly("NotApplicable", absent).inOrder()
    }

    @Test
    fun `a new script triggers a refresh of the task's file list and gets a verdict after sync`() {
        val synced = SyncedRepository(temporary.resolve("synced"))
        synced.report(synced.main, scripts(cli, LISTED), app(cli, ""), emptyMap())
        val start = Instant.now()
        val ticks = AtomicLong()
        lateinit var wirings: Wirings
        val host = hostOver(synced.home, synced.worktree, syncing = { start.plusMillis(ticks.incrementAndGet()) }) { wirings = it }
        val analyzer = DetektAnalyzer(false, host, Loaders(DetektSettings::class.java))
        val made = "tools/made.settings.gradle.kts"
        synced.main.resolve(made).also { it.parent.createDirectories() }.writeText("")

        val read = analyzer.plan(Target(synced.worktree, made, "", read = true)) as Plan.Skip
        val unasked = wirings.underWay()
        val before = analyzer.plan(Target(synced.worktree, made, "")) as Plan.Skip
        wirings.settle(synced.worktree, made, Duration.ofMinutes(2))
        val after = analyzer.plan(Target(synced.worktree, made, ""))

        assertThat(read.reason).endsWith("is not known to be older than that. Sync again, or run :detekt with Gradle")
        assertThat(unasked).isEqualTo(0)
        assertThat(
            before.reason
        ).endsWith("A sync that lists them again was asked for: check again once it has ended, or run :detekt with Gradle")
        assertThat(after).isEqualTo(Plan.NotApplicable)
    }

    @Test
    fun `an unmatched Kotlin file waits for a stale build to sync and is uncovered if the build is current`() {
        val stale = """{"path": ":app", "dir": "app", "script": "app/build.gradle.kts", "scriptHash": "0", "sections": {"detekt": {"version": "2.0.0",
            "plugins": [], "classpath": ["$cli"], "tasks": [{"name": "detekt", "typed": false, "checked": true, "configs": [],
            "sources": [{"path": "app/src/main/kotlin"}]}]}}}"""
        val plans = { host: Host, target: Target ->
            listOf(false, true).map { DetektAnalyzer(it, host, Loaders(DetektSettings::class.java)).plan(target) }
        }
        val current = SyncedEngine(temporary.resolve("current"), ROOT_PROJECT, app(cli, ""))
        val engine = SyncedEngine(temporary.resolve("engine"), ROOT_PROJECT, stale, runner = SyncedOnce())
        engine.synced.main.resolve("app/build.gradle.kts").writeText("plugins {}\n")
        val added = "app/src/suite/kotlin/A.kt"
        val read =
            object : Build by engine.host.build {
                override fun standingSync(checkout: Checkout, relPath: String): String =
                    "left as it is"
            }
        val settled =
            object : Host by engine.host {
                override val build = read
            }

        val synced = plans(current.host, current.target(added, "")).map { it.toString() }
        val waiting = plans(engine.host, engine.target(added, "")).map { it as Plan.Skip }
        val left = plans(settled, engine.target(added, "")).map { it.toString() }

        assertThat(synced).containsExactly("NotApplicable", "NotApplicable")
        assertThat(waiting.map { it.reason })
            .containsExactly(
                "a build script changed since the build was synced: whether a detekt task reads the file is known once it is synced again",
                "a build script changed since the build was synced: whether a detekt task with type resolution reads the file is known " +
                    "once it is synced again",
            )
            .inOrder()
        assertThat(waiting.all { it.sync }).isTrue()
        assertThat(left).containsExactly("NotApplicable", "NotApplicable")
        assertThat(plans(engine.host, engine.target("app/src/suite/notes.md", "")).map { it.toString() })
            .containsExactly("NotApplicable", "NotApplicable")
    }

    @Test
    fun `a Kotlin file in a source set added since sync waits for the build to sync`() {
        val engine =
            SyncedEngine(temporary.resolve("engine"), ROOT_PROJECT, app(cli, "").replace(""""script":""", """"sets": ["main"], "script":"""))
        val added = "app/src/suite/kotlin/A.kt"
        val before = DetektAnalyzer(false, engine.host, Loaders(DetektSettings::class.java)).plan(engine.target(added, ""))
        engine.synced.main.resolve("app/src/suite/kotlin").createDirectories()

        val gained = DetektAnalyzer(false, engine.host, Loaders(DetektSettings::class.java)).plan(engine.target(added, ""))

        assertThat(before).isEqualTo(Plan.NotApplicable)
        assertThat((gained as Plan.Skip).reason)
            .isEqualTo(
                "a build script changed since the build was synced: whether a detekt task reads the file is known once it is synced again"
            )
    }

    @Test
    fun `leaves new files uncovered for explicit paths, excluded names or non-Kotlin files`() {
        val made = "tools/made.settings.gradle.kts"
        val others = listOf("tools/made.draft.kts", "tools/notes.md")

        val named = planned("named", scripts(cli, NAMED), Instant.now(), listOf(made), listOf(made))
        val listed = planned("listed", scripts(cli, LISTED), Instant.now(), others, others)

        assertThat(named + listed).containsExactly("NotApplicable", "NotApplicable", "NotApplicable")
    }

    @Test
    fun `if git cannot list builds, skips only Kotlin files with or without type resolution`() {
        val files = listOf("app/src/main/kotlin/A.kt", "build.gradle.kts", "README.md")

        val plans =
            listOf(false, true).map { full ->
                unlisted(temporary.resolve("full-$full"), files) { DetektAnalyzer(full, it, Loaders(DetektSettings::class.java)) }
            }

        assertThat(plans.distinct()).containsExactly(listOf(UNLISTED, UNLISTED, "NotApplicable"))
    }

    @Test
    fun `uses detekt defaults when the task names no config`() {
        assertThat(plan("plan", "", emptyList())).isInstanceOf(Plan.Run::class.java)
    }

    @Test
    fun `runs the task with its specified configs`() {
        val both = listOf("config/detekt.yml", "config/more.yml")

        assertThat(plan("plan", """"config/detekt.yml", "config/more.yml"""", both)).isInstanceOf(Plan.Run::class.java)
    }

    @Test
    fun `runs detekt from build-resolved jars and rules from worktree builds or Gradle downloads`() {
        val resolved = """"classpath": ["$cli"], "pluginClasspath": ["$RULE_JAR", "$cli"]"""

        val built = plan("built", "", emptyList(), resolved, jars = mapOf(RULE_JAR to true))
        val unbuilt = plan("unbuilt", "", emptyList(), resolved) as Plan.Skip
        val named =
            plan("named", "", emptyList(), resolved, ROOT_PROJECT.replace("{", """{"builders": {"$RULE_JAR": ":rules:jar"}, """)) as Plan.Skip

        assertThat(built).isInstanceOf(Plan.Run::class.java)
        assertThat(unbuilt.reason).isEqualTo("no worktree has built $RULE_JAR (the sync named no task that builds it)")
        assertThat(unbuilt.tasks).isEmpty()
        assertThat(named.reason).isEqualTo("no worktree has built $RULE_JAR (:rules:jar builds it)")
        assertThat(named.tasks).containsExactly(":rules:jar")
    }

    @Test
    fun `skips detekt and names the incomplete locally built jar for detekt or its rules`() {
        val partial = mapOf(RULE_JAR to false)

        val rules = plan("rules", "", emptyList(), """"classpath": ["$cli"], "pluginClasspath": ["$RULE_JAR"]""", jars = partial) as Plan.Skip
        val tool = plan("tool", "", emptyList(), """"classpath": ["$cli", "$RULE_JAR"]""", jars = partial) as Plan.Skip

        assertThat(rules.reason).isEqualTo("$RULE_JAR is not a whole jar, as while its build writes it: check the file again once it is built")
        assertThat(rules.reason).isEqualTo(tool.reason)
    }

    @Test
    fun `explains why detekt was skipped if a resolved jar is missing or Gradle resolved none`() {
        val gone = fetched.resolve("gone.jar")

        val missing = plan("missing", "", emptyList(), """"classpath": ["$cli", "$gone"]""") as Plan.Skip
        val rules = plan("rules", "", emptyList(), """"classpath": ["$cli"], "pluginClasspath": ["$gone"]""") as Plan.Skip
        val unable = plan("unable", "", emptyList(), """"unable": "Could not find dev.detekt:detekt-cli:2.0.0."""") as Plan.Skip
        val unreported = plan("unreported", "", emptyList(), """"classpath": []""") as Plan.Skip

        assertThat(missing.reason).isEqualTo("$gone is gone, a jar of detekt: sync again")
        assertThat(rules.reason).isEqualTo("$gone is gone, a jar of detekt's rules: sync again")
        assertThat(unable.reason).isEqualTo("Gradle could not resolve detekt's jars: Could not find dev.detekt:detekt-cli:2.0.0.")
        assertThat(unreported.reason).isEqualTo("the build was synced before a sync reported detekt's jars: sync again")
    }

    @Test
    fun `skips the task if any specified config is missing`() {
        val skipped = plan("plan", """"config/detekt.yml", "config/more.yml"""", listOf("config/detekt.yml")) as Plan.Skip

        assertThat(skipped.reason).endsWith("config/more.yml is gone, a config of detekt")
    }
}
