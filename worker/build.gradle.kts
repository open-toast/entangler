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

plugins {
    id("entangler.kotlin")
    id("entangler.serialization")
    id("entangler.benchmarks")
    id("com.github.gmazzo.buildconfig")
    application
}

val toolHalves =
    configurations.create("toolHalves") {
        isCanBeConsumed = false
        isTransitive = false
    }

val syncLogic =
    configurations.create("syncLogic") {
        isCanBeConsumed = false
        isTransitive = false
    }

val gradleAgent =
    configurations.create("gradleAgent") {
        isCanBeConsumed = false
        isTransitive = false
    }

val syncPlugins =
    configurations.create("syncPlugins") {
        isCanBeConsumed = false
    }

val ktlintFixture = toolClasspath("ktlintFixture")
val detektFixture = toolClasspath("detektFixture")
val bufFixture = bufExecutable("bufFixture")

dependencies {
    implementation(project(":analyzer-api"))
    implementation(project(":event-log"))
    implementation(project(":harness-api"))
    implementation(libs.caffeine)
    implementation(libs.gradle.tooling.api)
    implementation(libs.hdrhistogram)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.tomlj)

    runtimeOnly(project(":analyzer-buf"))
    runtimeOnly(project(":analyzer-detekt"))
    runtimeOnly(project(":analyzer-lint"))
    runtimeOnly(project(":analyzer-spotless"))
    runtimeOnly(project(":harness-antigravity"))
    runtimeOnly(project(":harness-claude"))
    runtimeOnly(project(":harness-codex"))
    runtimeOnly(project(":harness-devin"))
    runtimeOnly(project(":harness-opencode"))
    runtimeOnly(project(":harness-pi"))

    testImplementation(project(":analyzer-buf"))
    testImplementation(project(":analyzer-detekt"))
    testImplementation(project(":analyzer-lint"))
    testImplementation(project(":analyzer-spotless"))
    testImplementation(project(":harness-antigravity"))
    testImplementation(project(":harness-claude"))
    testImplementation(project(":harness-codex"))
    testImplementation(project(":harness-devin"))
    testImplementation(project(":harness-opencode"))
    testImplementation(project(":harness-pi"))
    testImplementation(testFixtures(project(":analyzer-api")))
    testImplementation(testFixtures(project(":harness-api")))
    testImplementation(gradleTestKit())

    "benchmarksImplementation"(project(":analyzer-detekt"))
    "benchmarksImplementation"(project(":analyzer-lint"))
    "benchmarksImplementation"(project(":harness-claude"))

    gradleAgent(project(":gradle-agent"))

    syncLogic(project(":analyzer-buf:sync"))
    syncLogic(project(":analyzer-detekt:sync"))
    syncLogic(project(":analyzer-lint:sync"))
    syncLogic(project(":analyzer-spotless:sync"))
    syncLogic(project(":sync"))

    syncPlugins(libs.buf.gradlePlugin)
    syncPlugins(libs.detekt.gradlePlugin)
    syncPlugins(libs.kotlin.gradlePlugin)
    syncPlugins(libs.ksp.gradlePlugin)
    syncPlugins(libs.protobuf.gradlePlugin)
    syncPlugins(libs.spotless.gradlePlugin)

    ktlintFixture(libs.ktlint.cli)
    detektFixture(libs.detekt.cli)

    toolHalves(libs.kotlin.stdlib)
    toolHalves(libs.slf4j.api)
    toolHalves(libs.slf4j.nop)
    toolHalves(project(":analyzer-detekt:tool"))
    toolHalves(project(":analyzer-lint:tool"))
    toolHalves(project(":analyzer-spotless:tool"))
}

friendOf(configurations.testRuntimeClasspath.get(), "analyzer-")
heapReadingTests()

fun Task.fixtures(arguments: MutableList<CommandLineArgumentProvider>) {
    val launcher = layout.settingsDirectory.file("bin/entangle")
    val syncScript = layout.settingsDirectory.file("sync/model.init.gradle")
    val logicJar: FileCollection = syncLogic
    val pluginJars: FileCollection = syncPlugins
    val toolJars: FileCollection = toolHalves
    val agentJar: FileCollection = gradleAgent
    val ktlintJars: FileCollection = ktlintFixture
    val ktlint = libs.versions.ktlint.get()
    val detektJars: FileCollection = detektFixture
    val detekt = libs.versions.detekt.get()
    val bufExe: FileCollection = bufFixture
    val buf = libs.versions.buf.asProvider().get()
    inputs.file(launcher).withPropertyName("launcher").withPathSensitivity(PathSensitivity.NONE)
    inputs.file(syncScript).withPropertyName("syncScript").withPathSensitivity(PathSensitivity.NONE)
    inputs.files(logicJar).withPropertyName("syncLogic").withNormalizer(ClasspathNormalizer::class)
    inputs.files(pluginJars).withPropertyName("syncPlugins").withNormalizer(ClasspathNormalizer::class)
    inputs.files(toolJars).withPropertyName("toolHalves").withNormalizer(ClasspathNormalizer::class)
    inputs.files(agentJar).withPropertyName("gradleAgent").withNormalizer(ClasspathNormalizer::class)
    inputs.files(ktlintJars).withPropertyName("ktlintFixture").withNormalizer(ClasspathNormalizer::class)
    inputs.property("ktlint", ktlint)
    inputs.files(detektJars).withPropertyName("detektFixture").withNormalizer(ClasspathNormalizer::class)
    inputs.property("detekt", detekt)
    inputs.files(bufExe).withPropertyName("bufExe").withPathSensitivity(PathSensitivity.NONE)
    inputs.property("buf", buf)
    arguments.add(
        CommandLineArgumentProvider {
            listOf(
                "-Dentangler.launcher=${launcher.asFile}",
                "-Dentangler.syncScript=${syncScript.asFile}",
                "-Dentangler.syncLogic=${logicJar.asPath}",
                "-Dentangler.syncPlugins=${pluginJars.asPath}",
                "-Dentangler.tools=${toolJars.asPath}",
                "-Dentangler.agent=${agentJar.asPath}",
                "-Dentangler.ktlintJars=${ktlintJars.asPath}",
                "-Dentangler.ktlint=$ktlint",
                "-Dentangler.detektJars=${detektJars.asPath}",
                "-Dentangler.detekt=$detekt",
                "-Dentangler.bufExe=${bufExe.singleFile}",
                "-Dentangler.buf=$buf",
            )
        }
    )
}

tasks.test {
    fixtures(jvmArgumentProviders)
    environment("ENTANGLER_RUNTIME", temporaryDir.resolve("runtime").path)
}

tasks.named<Mutate>("mutate") {
    fixtures(jvmArgumentProviders)
    environment.put("ENTANGLER_RUNTIME", temporaryDir.resolve("runtime").path)
}

application {
    mainClass.set("com.toasttab.entangler.MainKt")
}

buildConfig {
    packageName("com.toasttab.entangler")
    buildConfigField(
        "COMMIT",
        providers
            .exec {
                commandLine("git", "-C", layout.settingsDirectory.asFile.path, "rev-parse", "HEAD")
                isIgnoreExitValue = true
            }.standardOutput.asText
            .map { it.trim() },
    )
}

tasks.startScripts {
    enabled = false
}

distributions.main {
    distributionBaseName.set("entangler")
    contents {
        into("bin") {
            from(layout.settingsDirectory.dir("bin")) {
                include("entangle", "entangle-mcp")
                filePermissions { unix("rwxr-xr-x") }
            }
        }
        into("tools") {
            from(toolHalves)
        }
        into("sync") {
            from(syncLogic)
            from(layout.settingsDirectory.file("sync/model.init.gradle"))
        }
        into("agent") {
            from(gradleAgent)
        }
        into("extensions") {
            from(layout.settingsDirectory.file("extensions/README.md"))
        }
    }
}

configurations.consumable("installation") {
    attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named(INSTALLATION)) }
    outgoing.artifact(tasks.distZip)
}

tasks.installDist {
    description =
        "Installs the launchers, the worker, the analyzers' tool halves and the sync under the root build/install/worker, or the directory -Pdist names."
    into(layout.settingsDirectory.dir(providers.gradleProperty("dist").orElse("build/install/worker")))
    val javaHome = javaToolchains.launcherFor(java.toolchain).map { it.metadata.installationPath.asFile.absolutePath }
    inputs.property("javaHome", javaHome)
    doLast {
        destinationDir.resolve("java-home").writeText(javaHome.get() + "\n")
    }
}

tasks.distTar {
    compression = Compression.GZIP
    archiveExtension.set("tar.gz")
}
