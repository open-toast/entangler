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

package com.toasttab.entangler.analyzer.shared

import com.intellij.openapi.util.text.StringUtilRt
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.impl.PsiFileFactoryImpl
import com.intellij.testFramework.LightVirtualFile
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KaDanglingFileModuleImpl
import org.jetbrains.kotlin.analysis.api.projectStructure.KaDanglingFileResolutionMode
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.projectStructure.explicitModule
import org.jetbrains.kotlin.idea.KotlinFileType
import org.jetbrains.kotlin.idea.KotlinLanguage
import org.jetbrains.kotlin.psi.KtFile
import java.nio.file.Path

@OptIn(KaExperimentalApi::class, KaPlatformInterface::class)
internal fun kotlinFile(module: KaSourceModule, path: Path, content: String, beside: Map<Path, String>): KtFile {
    val factory = PsiFileFactory.getInstance(module.project) as PsiFileFactoryImpl
    val sources =
        (listOf(path to content) + beside.toList()).map { (where, text) ->
            val file = PathedFile(where, StringUtilRt.convertLineSeparators(text.removePrefix("\uFEFF")))
            checkNotNull(factory.trySetupPsiForFile(file, KotlinLanguage.INSTANCE, true, false)) as KtFile
        }
    val together = KaDanglingFileModuleImpl(sources, module, KaDanglingFileResolutionMode.PREFER_SELF)
    sources.forEach { it.explicitModule = together }
    return sources.first()
}

private class PathedFile(
    private val real: Path,
    text: String
) : LightVirtualFile(real.fileName.toString(), KotlinFileType.INSTANCE, text) {
    override fun getPath(): String =
        real.toString()
}
