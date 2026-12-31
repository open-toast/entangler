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

package com.example.todo.notes

import dagger.Component
import javax.inject.Inject

/** Says where a journey through the notes begins. */
class Guide
@Inject
constructor() {
    /** The first thing to do. */
    fun start(): String =
        "write a note"
}

/** What a journey is given. */
@Component
interface Journey {
    /** Who leads the journey. */
    fun guide(): Guide
}
