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

package com.toasttab.entangler.rules

import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

/** A rule that flags each comment, KDoc block or string literal containing an em dash (U+2014). */
class NoEmDash(
    config: Config
) : Rule(config, "Comments and strings are written without the em dash.") {
    override fun visitKtFile(file: KtFile) {
        super.visitKtFile(file)
        val text = file.text
        text
            .indices
            .filter { text[it] == EM_DASH }
            .mapNotNull { file.findElementAt(it)?.prose() }
            .distinct()
            .forEach { report(Finding(Entity.from(it), "Write this without the em dash, U+2014.")) }
    }

    private fun PsiElement.prose(): PsiElement? =
        parentsWithSelf.lastOrNull { it is PsiComment || it is KtStringTemplateExpression }
}

private val EM_DASH = Char(0x2014)
