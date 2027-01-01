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

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
import org.jetbrains.kotlin.fileClasses.JvmFileClassUtil
import org.jetbrains.kotlin.fir.declarations.FirCallableDeclaration
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.idea.references.KtReference
import org.jetbrains.kotlin.load.kotlin.JvmPackagePartSource
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.psi.KtClassLikeDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.psiUtil.getParentOfType

internal data class Copy(
    val source: String,
    val held: String
)

internal class Learned {
    private val copies = HashMap<String, MutableSet<String>>()

    fun learn(won: Set<Copy>) {
        won.forEach { copies.getOrPut(it.source) { HashSet() } += it.held }
    }

    fun all(): Set<String> =
        copies.values.flatMapTo(HashSet()) { it }

    fun hidden(): Set<Copy> =
        copies.flatMapTo(HashSet()) { (source, held) -> held.map { Copy(source, it) } }

    fun of(paths: List<String>): Set<String> =
        paths.flatMapTo(HashSet()) { copies[it].orEmpty() }
}

/**
 * An import can resolve to both a compiled copy and a declaration in [sources]. Only a use in [target] shows which one
 * won.
 */
internal fun copies(session: KaSession, target: KtFile, sources: List<KtFile>): Set<Copy> {
    val held = HashMap<String, String>()
    for (file in sources) {
        held[JvmFileClassUtil.getFileClassInfoNoResolve(file).fileClassFqName.asString().replace('.', '/')] = file.virtualFilePath
        file.declarations.filterIsInstance<KtClassLikeDeclaration>().mapNotNull { it.getClassId() }.forEach {
            held[it.asString()] =
                file.virtualFilePath
        }
    }
    val found = HashSet<Copy>()
    target.accept(
        object : KtTreeVisitorVoid() {
            override fun visitKtElement(element: KtElement) {
                for (reference in element.references) {
                    if (reference is KtReference) {
                        val resolved = with(session) { reference.resolveToSymbols() }
                        val (compiled, sourced) = resolved.partition { it.origin == KaSymbolOrigin.LIBRARY }
                        if (sourced.isEmpty() || element.getParentOfType<KtImportDirective>(false) == null) {
                            compiled.forEach { symbol ->
                                val read = part(symbol) ?: owner(symbol)?.outermostClassId?.asString()
                                held[read]?.let { found += Copy(it, checkNotNull(read)) }
                            }
                        }
                    }
                }
                super.visitKtElement(element)
            }
        }
    )
    return found
}

internal fun telling(): Boolean =
    runCatching { Class.forName(SYMBOL).getMethod(FIR_SYMBOL) }.isSuccess

@OptIn(SymbolInternals::class)
private fun part(symbol: KaSymbol): String? {
    val read = symbol.javaClass.methods.firstOrNull { it.name == FIR_SYMBOL && it.parameterCount == 0 } ?: return null
    val declaration = (read.invoke(symbol) as? FirBasedSymbol<*>)?.fir as? FirCallableDeclaration
    return (declaration?.containerSource as? JvmPackagePartSource)?.className?.internalName
}

private fun owner(symbol: KaSymbol): ClassId? =
    (symbol as? KaClassLikeSymbol)?.classId ?: (symbol as? KaCallableSymbol)?.callableId?.classId

private const val SYMBOL = "org.jetbrains.kotlin.analysis.api.fir.symbols.KaFirSymbol"
private const val FIR_SYMBOL = "getFirSymbol"
