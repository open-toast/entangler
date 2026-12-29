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

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.psi.KtClass

/** A rule that flags `ByteArray` constructor parameters in data classes because generated equality checks compare arrays by identity. */
class NoByteArrayInDataClass(
    config: Config
) : Rule(config, "A data class compares a ByteArray by identity, so two equal values are not equal.") {
    override fun visitClass(klass: KtClass) {
        super.visitClass(klass)
        if (!klass.isData()) {
            return
        }
        klass
            .primaryConstructorParameters
            .filter { it.typeReference?.text?.removeSuffix("?") in BYTES }
            .forEach { report(Finding(Entity.atName(it), "${it.name} is a ByteArray in the data class ${klass.name}.")) }
    }
}

private val BYTES = setOf("ByteArray", "kotlin.ByteArray")
