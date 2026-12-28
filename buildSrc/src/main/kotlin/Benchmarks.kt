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

import kotlinx.benchmark.gradle.BenchmarksExtension
import org.gradle.api.Project
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.getByType
import org.jetbrains.kotlin.allopen.gradle.AllOpenExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

/**
 * Adds a `benchmarks` source set with access to internal declarations in the main sources. Configures kotlinx-benchmark
 * to run [warmups] warmup iterations followed by [iterations] measured iterations in a single fork. Each iteration lasts
 * [seconds] seconds.
 */
fun Project.benchmarks(warmups: Int, iterations: Int, seconds: Long) {
    pluginManager.apply("org.jetbrains.kotlin.plugin.allopen")
    pluginManager.apply("org.jetbrains.kotlinx.benchmark")

    extensions.getByType<SourceSetContainer>().create("benchmarks")

    configure<KotlinJvmProjectExtension> {
        target.compilations.getByName("benchmarks").associateWith(target.compilations.getByName("main"))
    }

    configure<AllOpenExtension> {
        annotation("org.openjdk.jmh.annotations.State")
    }

    configure<BenchmarksExtension> {
        targets.register("benchmarks")
        configurations.named("main") {
            this.warmups = warmups
            this.iterations = iterations
            iterationTime = seconds
            iterationTimeUnit = "s"
            mode = "avgt"
            outputTimeUnit = "us"
            advanced("jvmForks", 1)
        }
    }

    dependencies {
        "benchmarksImplementation"(catalog.library("kotlinx-benchmark-runtime"))
    }
}
