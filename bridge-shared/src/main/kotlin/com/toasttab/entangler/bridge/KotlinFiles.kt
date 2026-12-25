package com.toasttab.entangler.bridge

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
internal fun kotlinFile(module: KaSourceModule, path: Path, content: String): KtFile {
    val file = PathedFile(path, StringUtilRt.convertLineSeparators(content.removePrefix("\uFEFF")))
    val source = (
        PsiFileFactory.getInstance(
            module.project
        ) as PsiFileFactoryImpl
        ).trySetupPsiForFile(file, KotlinLanguage.INSTANCE, true, false) as KtFile
    source.explicitModule = KaDanglingFileModuleImpl(listOf(source), module, KaDanglingFileResolutionMode.PREFER_SELF)
    return source
}

private class PathedFile(
    private val real: Path,
    text: String
) : LightVirtualFile(real.fileName.toString(), KotlinFileType.INSTANCE, text) {
    override fun getPath(): String =
        real.toString()
}
