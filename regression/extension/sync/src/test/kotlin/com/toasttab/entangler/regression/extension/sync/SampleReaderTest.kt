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

package com.toasttab.entangler.regression.extension.sync

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.sync.Checkout
import com.toasttab.entangler.sync.at
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SampleReaderTest(
    @TempDir temporary: Path
) {
    private val checkout = Checkout(temporary)

    @Test
    fun `marks projects with sampleCheck as checked and assigns the task only to the sample analyzer`() {
        val app = checkout.child("app")
        app.tasks.register("sampleCheck")

        val reported = checkout.reported(app)

        assertThat(reported.at("sections")["sample"]).isEqualTo(mapOf("path" to ":app", "checked" to true))
        assertThat(reported.at("tasks")).containsExactly("sampleCheck", listOf("sample"))
    }

    @Test
    fun `marks projects without sampleCheck as unchecked and assigns no tasks to the sample analyzer`() {
        checkout.project.tasks.register("check")

        val reported = checkout.reported()

        assertThat(reported.at("sections")["sample"]).isEqualTo(mapOf("path" to ":", "checked" to false))
        assertThat(reported.at("tasks")).isEmpty()
    }
}
