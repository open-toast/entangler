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

package com.toasttab.entangler.analyzer.detekt

import com.toasttab.entangler.analyzer.api.BaselineIndex
import com.toasttab.entangler.analyzer.api.baselineSpans
import com.toasttab.entangler.analyzer.api.find

internal fun detektBaseline(bytes: ByteArray): BaselineIndex {
    val spans =
        baselineSpans(bytes, { bytes.find(ID_OPEN, it) }, ID_CLOSE) { at, end ->
            val firstColon = bytes.find(COLON, at)
            val secondColon = bytes.find(COLON, firstColon + 1)
            if (firstColon in at..<end &&
                secondColon in firstColon..<end
            ) {
                listOf(bytes.decodeToString(firstColon + 1, secondColon))
            } else {
                emptyList()
            }
        }
    return BaselineIndex(DETEKT_HEAD, DETEKT_TAIL, spans)
}

private val COLON = ":".toByteArray()
private val ID_OPEN = "<ID>".toByteArray()
private val ID_CLOSE = "</ID>".toByteArray()
private val DETEKT_HEAD =
    ("<?xml version=\"1.0\" ?>\n<SmellBaseline>\n" + "<ManuallySuppressedIssues></ManuallySuppressedIssues>\n<CurrentIssues>\n").toByteArray()
private val DETEKT_TAIL = "</CurrentIssues>\n</SmellBaseline>\n".toByteArray()
