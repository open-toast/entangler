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

import org.gradle.api.Project
import org.gradle.api.reporting.ReportingExtension
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.testing.jacoco.plugins.JacocoCoverageReport
import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport

/**
 * Configures JaCoCo to report line coverage of the project's main sources under `build/reports/jacoco` after each test
 * run.
 */
fun Project.measured() {
    pluginManager.apply("jacoco")

    tasks.named("test") {
        finalizedBy("jacocoTestReport")
    }

    tasks.named<JacocoReport>("jacocoTestReport") {
        dependsOn("test")
    }
}

/** Fails `check` if the project's own tests cover less than the fraction of lines specified by [minimum], such as `0.9`. */
fun Project.coverage(minimum: String) {
    measured()

    tasks.named<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
        dependsOn("test")
        violationRules {
            rule {
                limit {
                    counter = "LINE"
                    this.minimum = minimum.toBigDecimal()
                }
            }
        }
    }

    tasks.named("check") {
        dependsOn("jacocoTestCoverageVerification")
    }
}

/**
 * Reports line coverage across all measured projects' main sources. Tests in one module count toward coverage of another.
 *
 * Fails `check` if coverage falls below either threshold. Both thresholds are fractions such as `0.9`.
 *
 * `build/reports/jacoco/testCodeCoverageReport` shows coverage from tests across all projects. These tests must cover at
 * least [tests] of the lines.
 *
 * `build/reports/jacoco/regressionTestCodeCoverageReport` adds coverage from the regression suite's JVM and the worker it
 * starts. Combined coverage must reach [all]. If missing prerequisites cause the suite to skip its commands, the worker runs
 * nothing and only [tests] applies.
 */
fun Project.buildCoverage(tests: String, all: String) {
    pluginManager.apply("jacoco-report-aggregation")
    subprojects.forEach { dependencies.add("jacocoAggregation", dependencies.project(mapOf("path" to it.path))) }
    val reports = extensions.getByType<ReportingExtension>().reports
    reports.register<JacocoCoverageReport>("testCodeCoverageReport") { testSuiteName.set("test") }
    reports.register<JacocoCoverageReport>("regressionTestCodeCoverageReport") { testSuiteName.set(REGRESSION_SUITE) }
    val tested = tasks.named<JacocoReport>("testCodeCoverageReport")
    val everything = tasks.named<JacocoReport>("regressionTestCodeCoverageReport")
    listOf(tested, everything).forEach { report ->
        report.configure {
            val compiled = files(classDirectories.from.toList())
            classDirectories.setFrom(compiled.asFileTree.matching { exclude(COMPILED_TWICE) })
        }
    }
    val regression = files(everything.map { it.executionData.from.toList() })
    everything.configure {
        executionData.from(tested.map { it.executionData })
    }
    val verifications =
        listOf(tested to tests, everything to all).map { (report, minimum) ->
            tasks.register<JacocoCoverageVerification>(report.name.removeSuffix("Report") + "Verification") {
                executionData.from(report.map { it.executionData })
                classDirectories.from(report.map { it.classDirectories })
                sourceDirectories.from(report.map { it.sourceDirectories })
                violationRules {
                    rule {
                        limit {
                            counter = "LINE"
                            this.minimum = minimum.toBigDecimal()
                        }
                    }
                }
            }
        }
    verifications.last().configure {
        onlyIf("the regression suite ran its worker") { regression.any { it.name == WORKER_COVERAGE && it.exists() } }
    }
    tasks.named("check") {
        dependsOn(tested, everything, verifications)
    }
}

/** The name of the test suite that runs regression commands in projects that have one. */
const val REGRESSION_SUITE = "regressionTest"

/** The name of the coverage file the regression worker writes under the project's `build/jacoco` directory. */
const val WORKER_COVERAGE = "regressionWorker.exec"

/** Each tool half compiles the shared sources separately. JaCoCo cannot tell the resulting classes apart by name. */
private const val COMPILED_TWICE = "com/toasttab/entangler/analyzer/shared/**"
