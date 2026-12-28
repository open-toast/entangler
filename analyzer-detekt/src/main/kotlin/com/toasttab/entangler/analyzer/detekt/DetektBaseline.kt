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
