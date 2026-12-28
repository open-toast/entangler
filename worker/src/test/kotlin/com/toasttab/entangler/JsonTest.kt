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
import java.io.ByteArrayInputStream

class JsonTest {
    @Test
    fun `reads one json object without waiting for the stream to end`() {
        val stream = ByteArrayInputStream("""  {"a":"}\"{","b":{"c":1}}{"next":true}""".toByteArray())

        assertThat(readJsonObject(stream)).isEqualTo("""{"a":"}\"{","b":{"c":1}}""")
        assertThat(readJsonObject(stream)).isEqualTo("""{"next":true}""")
        assertThat(readJsonObject(stream)).isNull()
    }
}
