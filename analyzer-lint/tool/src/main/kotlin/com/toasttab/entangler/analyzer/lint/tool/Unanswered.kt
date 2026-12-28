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

package com.toasttab.entangler.analyzer.lint.tool

import com.android.ide.common.rendering.api.ResourceNamespace
import com.android.ide.common.resources.ResourceItem
import com.android.ide.common.resources.ResourceRepository
import com.android.resources.ResourceType
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.Scope

/**
 * In a build, the check skips resources whose files it never received. With a Kotlin file alone, it gets no resource files
 * and can report a problem just because a repository lookup returned nothing.
 */
internal class Unanswered {
    private data class Asked(
        val detector: Class<*>,
        val type: ResourceType,
        val name: String
    )

    private val asked = mutableSetOf<Asked>()

    fun noting(resources: ResourceRepository): ResourceRepository =
        object : ResourceRepository by resources {
            override fun getResources(namespace: ResourceNamespace, resourceType: ResourceType, resourceName: String): List<ResourceItem> {
                val items = resources.getResources(namespace, resourceType, resourceName)
                if (items.isEmpty()) {
                    asking()?.let { asked += Asked(it, resourceType, resourceName) }
                }
                return items
            }
        }

    fun explains(issue: Issue, named: () -> Collection<Pair<ResourceType, String>>): Boolean {
        val implementation = issue.implementation
        if (Scope.RESOURCE_FILE !in implementation.scope || asked.none { it.detector == implementation.detectorClass }) {
            return false
        }
        return named().any { (type, name) -> Asked(implementation.detectorClass, type, name) in asked }
    }

    private fun asking(): Class<*>? =
        WALKER.walk { frames -> frames.map { it.declaringClass }.filter(Detector::class.java::isAssignableFrom).findFirst().orElse(null) }
}

private val WALKER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
