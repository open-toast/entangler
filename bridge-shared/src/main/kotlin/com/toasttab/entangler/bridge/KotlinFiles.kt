package com.toasttab.entangler.bridge

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtilRt
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.impl.PsiFileFactoryImpl
import com.intellij.testFramework.LightVirtualFile
import org.jetbrains.kotlin.idea.KotlinFileType
import org.jetbrains.kotlin.idea.KotlinLanguage
import org.jetbrains.kotlin.psi.KtFile
import java.nio.file.Path

internal fun kotlinFile(project: Project, path: Path, content: String): KtFile {
    val file = PathedFile(path, StringUtilRt.convertLineSeparators(content))
    return (PsiFileFactory.getInstance(project) as PsiFileFactoryImpl).trySetupPsiForFile(file, KotlinLanguage.INSTANCE, true, false) as KtFile
}

private class PathedFile(
    private val real: Path,
    text: String
) : LightVirtualFile(real.fileName.toString(), KotlinFileType.INSTANCE, text) {
    override fun getPath(): String =
        real.toString()
}
