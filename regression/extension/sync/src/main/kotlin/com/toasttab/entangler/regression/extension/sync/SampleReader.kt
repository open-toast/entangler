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

import com.toasttab.entangler.sync.ProjectReader
import com.toasttab.entangler.sync.Section
import com.toasttab.entangler.sync.SectionReader
import com.toasttab.entangler.sync.entry
import com.toasttab.entangler.sync.section

/** The sample extension's sync reader. It reports each project's path and identifies `sampleCheck` as the sample analyzer's task. */
class SampleReader : SectionReader {
    override val id: String = "sample"

    override fun read(reader: ProjectReader): Section {
        val checked = SAMPLE_CHECK in reader.types
        if (checked) {
            reader.analysis[SAMPLE_CHECK] = id
        }
        return section(entry("path" to reader.project.path, "checked" to checked))
    }
}

private const val SAMPLE_CHECK = "sampleCheck"
