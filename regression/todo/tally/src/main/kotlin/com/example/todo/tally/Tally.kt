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

package com.example.todo.tally

import com.example.todo.clock.Clock

/** Counts the days since a tally was started, by what the [clock] tells. */
class Tally(
    private val clock: Clock
) {
    private val started = clock.today()

    /** How many days the tally has run. */
    fun days(): Long =
        clock.today() - started
}
