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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.xml.sax.SAXParseException
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class XmlTest(
    @TempDir temporary: Path
) {
    private val directory = temporary.resolve("xml").createDirectories()

    @Test
    fun `parses XML from the root element`() {
        val file = directory.resolve("module.xml").also { it.writeText("<module name=\"app\"><variant name=\"debug\"/></module>") }

        assertThat(parseXml(file).getAttribute("name")).isEqualTo("app")
    }

    @Test
    fun `rejects XML with a document type declaration`() {
        val file = directory.resolve("module.xml")
        file.writeText("<!DOCTYPE module [<!ENTITY held \"kept\">]><module name=\"&held;\"/>")

        assertThrows<SAXParseException> { parseXml(file) }
    }
}
