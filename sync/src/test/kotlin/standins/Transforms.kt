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

package com.android.build.gradle.internal.dependency

import org.gradle.api.artifacts.transform.InputArtifact
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformOutputs
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.work.DisableCachingByDefault

@DisableCachingByDefault
abstract class IdentityTransform : TransformAction<IdentityTransform.Parameters> {
    interface Parameters : TransformParameters {
        @get:Input
        @get:Optional
        val acceptNonExistentInputFile: Property<Boolean>
    }

    @get:InputArtifact
    abstract val inputArtifact: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val input = inputArtifact.get().asFile
        when {
            input.isDirectory -> outputs.dir(input)
            input.isFile -> outputs.file(input)
            parameters.acceptNonExistentInputFile.getOrElse(false) -> outputs.dir("empty")
            else -> throw IllegalArgumentException("File/directory does not exist: ${input.absolutePath}")
        }
    }
}

@DisableCachingByDefault
abstract class StampTransform : TransformAction<TransformParameters.None> {
    @get:InputArtifact
    abstract val inputArtifact: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val input = inputArtifact.get().asFile
        outputs.file("stamped-${input.name}").writeText(if (input.isFile) input.readText() else "")
    }
}

@DisableCachingByDefault
abstract class BrokenTransform : TransformAction<TransformParameters.None> {
    @get:InputArtifact
    abstract val inputArtifact: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs): Unit =
        error("cannot read ${inputArtifact.get().asFile.name}")
}
