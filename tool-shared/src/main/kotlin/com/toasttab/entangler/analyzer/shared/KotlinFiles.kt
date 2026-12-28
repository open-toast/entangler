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
internal fun kotlinFile(module: KaSourceModule, path: Path, content: String, beside: Map<Path, String> = emptyMap()): KtFile {
    val factory = PsiFileFactory.getInstance(module.project) as PsiFileFactoryImpl
    val sources =
        (listOf(path to content) + beside.toList()).map { (where, text) ->
            val file = PathedFile(where, StringUtilRt.convertLineSeparators(text.removePrefix("\uFEFF")))
            factory.trySetupPsiForFile(file, KotlinLanguage.INSTANCE, true, false) as KtFile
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
