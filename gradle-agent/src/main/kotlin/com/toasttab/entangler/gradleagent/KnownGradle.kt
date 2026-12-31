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

package com.toasttab.entangler.gradleagent

import org.objectweb.asm.ClassVisitor

internal class Patch(
    val module: String,
    val sha256: String,
    val rewrite: (ClassVisitor) -> ClassVisitor
)

private const val DEPENDENCY_MANAGEMENT = "gradle-dependency-management"

internal val knownGradle: Map<String?, Map<String, Patch>> =
    mapOf(
        "9.9.4" to
            mapOf(
                COMPATIBILITY_CHAIN to
                    Patch(DEPENDENCY_MANAGEMENT, "0ef3974d578e6daea7c5cc71ffcf97947e6b50631997474647b0c9b5a3bc4107") {
                        RuleChainRewrite(it, COMPATIBILITY_CHAIN)
                    },
                DISAMBIGUATION_CHAIN to
                    Patch(DEPENDENCY_MANAGEMENT, "62433e9a9e56e73a4330c403cf6b42d74e28966abf91a153117583abe6be4c56") {
                        RuleChainRewrite(it, DISAMBIGUATION_CHAIN)
                    },
                SCHEMA_CODEC to
                    Patch(
                        "$DEPENDENCY_MANAGEMENT-serialization-codecs",
                        "3c3944b49b418a96275e872560cf391fcd40ee8aaf0f26fca22199903d085621",
                        ::SchemaCodecRewrite,
                    ),
                ACTION_EXECUTOR to
                    Patch(
                        "../gradle-launcher",
                        "6383f7eb9ee7008c9ddffef53ee2089c955ccd3ada0ed189e8f92c624e568932",
                        ::ActionExecutorRewrite,
                    ),
                COMPONENT_PROVIDER to
                    Patch(
                        "gradle-composite-builds",
                        "57ba8c6dd26258e16658e99bae3e4c0660ee5f259c2b7321a1b5624d4fc1d81b",
                        ::ComponentProviderRewrite
                    ),
            )
    )
