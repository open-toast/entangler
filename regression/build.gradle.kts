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
    id("entangler.program")
    id("entangler.serialization")
}

application {
    mainClass.set("com.toasttab.entangler.regression.MainKt")
}

val sampleExtension =
    configurations.create("sampleExtension") {
        isCanBeConsumed = false
        isTransitive = false
    }

val sampleTool =
    configurations.create("sampleTool") {
        isCanBeConsumed = false
        isTransitive = false
    }

dependencies {
    implementation(project(":harness-opencode"))
    implementation(project(":harness-pi"))

    sampleExtension(project(":regression:extension"))
    sampleExtension(project(":regression:extension:sync"))
    sampleTool(project(":regression:extension:tool"))
}

distributions.main {
    contents {
        into("extension") {
            from(sampleExtension)
        }
        into("extension/sample-tool") {
            from(sampleTool)
        }
    }
}

val suitePorts = 48000
val suitePortCount = 1000

val measured = "com.toasttab.entangler.*:com.android.tools.lint.PooledMain*"

val installationArchive = installationArchive("installationArchive")
val llmposterArchive = llmposterArchive("llmposterArchive")

val regressionInstallation =
    tasks.register<Sync>("regressionInstallation") {
        description =
            "Lays out the installation the regression suite runs: the worker's distribution, the to-do app and the regression programs."
        from(zipTree(installationArchive.elements.map { it.single() })) {
            eachFile { relativePath = RelativePath(true, *relativePath.segments.drop(1).toTypedArray()) }
            includeEmptyDirs = false
        }
        from(layout.projectDirectory.dir("todo")) {
            into("regression/todo")
            exclude("**/build/**", "**/.gradle/**", "**/.kotlin/**", "local.properties")
        }
        from(tasks.installDist) {
            into("programs")
        }
        val ignored = layout.projectDirectory.file("todo/.gitignore")
        val copied = layout.buildDirectory.file("installation/regression/todo/.gitignore")
        inputs.file(ignored)
        doLast {
            ignored.asFile.copyTo(copied.get().asFile, overwrite = true)
        }
        into(layout.buildDirectory.dir("installation"))
        preserve {
            include("var/**")
            include("extensions/*.jar")
        }
    }

val llmposter =
    tasks.register<Sync>("llmposter") {
        description = "Unpacks llmposter, which answers a harness in a model's place in the regression suite."
        if (llmposterArchive.dependencies.isNotEmpty()) {
            from(tarTree(llmposterArchive.elements.map { it.single() }))
        }
        into(layout.buildDirectory.dir("llmposter"))
    }

val workerCoverage = layout.buildDirectory.file("jacoco/$WORKER_COVERAGE")
val suitePort =
    providers
        .gradleProperty("regressionPort")
        .orElse((suitePorts + Math.floorMod(layout.settingsDirectory.asFile.path.hashCode(), suitePortCount)).toString())

testing {
    suites {
        register<JvmTestSuite>(REGRESSION_SUITE) {
            useJUnitJupiter(libs.versions.junit)
            dependencies {
                compileOnly(project())
                compileOnly(project(":worker-client"))
                implementation(libs.truth)
                runtimeOnly(files(regressionInstallation.map { fileTree(it.destinationDir.resolve("programs/lib")) }))
            }
            targets.all {
                testTask.configure {
                    description = "Runs the regression programs against an installation built for them, on a port of its own."
                    val agent = zipTree(configurations.jacocoAgent.map { it.singleFile }).matching { include("jacocoagent.jar") }
                    val installation = regressionInstallation.map { it.destinationDir }
                    val state = layout.buildDirectory.dir("regression-worker")
                    val runtime = File("/tmp/entangler-regression-${suitePort.get()}")
                    val coverage = workerCoverage
                    val classes = measured
                    dependsOn(llmposter)
                    inputs.files(regressionInstallation.map { fileTree(it.destinationDir) { exclude("var/**", "extensions/*.jar") } })
                    inputs.files(llmposter)
                    inputs.property("port", suitePort)
                    listOf("CI", "ANDROID_HOME", "ANDROID_SDK_ROOT").forEach {
                        inputs.property(it, providers.environmentVariable(it).orElse(""))
                    }
                    outputs.file(coverage)
                    environment("ENTANGLER_PORT", suitePort.get())
                    listOf("LOGS", "CACHE", "CONFIG").forEach { environment("ENTANGLER_$it", state.get().dir(it.lowercase()).asFile.path) }
                    environment("ENTANGLER_RUNTIME", runtime.path)
                    systemProperty("entangler.llmposter", llmposter.get().destinationDir.resolve("llmposter").path)
                    doFirst {
                        coverage.get().asFile.delete()
                        installation.get().resolve("var").deleteRecursively()
                        state.get().asFile.deleteRecursively()
                        environment(
                            "ENTANGLER_OPTS",
                            "-javaagent:${agent.singleFile}=destfile=${coverage.get().asFile},append=true,includes=$classes"
                        )
                        systemProperty("entangler.installation", installation.get().path)
                    }
                    doLast {
                        runtime.deleteRecursively()
                    }
                }
            }
        }
    }
}

configurations.named("coverageDataElementsForRegressionTest") {
    outgoing.artifact(workerCoverage) {
        builtBy(tasks.named(REGRESSION_SUITE))
        type = ArtifactTypeDefinition.BINARY_DATA_TYPE
    }
}

tasks.check {
    dependsOn(testing.suites.named(REGRESSION_SUITE))
}
