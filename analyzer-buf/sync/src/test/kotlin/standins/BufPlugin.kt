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

@file:Suppress("InvalidPackageDeclaration")

package build.buf.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.Property
import java.io.File

abstract class LintTask : DefaultTask() {
    internal abstract val bufExecutable: ConfigurableFileCollection
    internal abstract val bufConfigFile: Property<File>
    internal abstract val hasWorkspace: Property<Boolean>
    internal abstract val hasProtobufGradlePlugin: Property<Boolean>
    internal abstract val v1SyntaxOnly: Property<Boolean>
    internal abstract val candidateProtoDirs: ConfigurableFileCollection
}

abstract class WriteWorkspaceYamlTask : DefaultTask() {
    internal abstract val candidateProtoDirs: ConfigurableFileCollection
}

class BufYamlGenerator {
    fun generate(config: File?, modules: List<String>): String =
        "rules of ${config?.name}\n" + modules.joinToString("") { "module $it\n" }
}
