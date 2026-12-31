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

package com.example.todo.notes.text

import com.example.todo.notes.Note

/** What a journey through the notes is made of. */
object Steps {
    /** Writes a note that holds [text]. */
    fun write(text: String): Note =
        Note(text)

    /** What [note] holds. */
    fun read(note: Note): String =
        note.text
}
