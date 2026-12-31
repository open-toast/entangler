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

package com.example.todo.agenda

import com.example.todo.clock.FixedClock
import kotlin.test.Test
import kotlin.test.assertEquals

class AgendaTest {
    @Test
    fun `what was planned for a day is due once the clock reaches it`() {
        FixedClock.day = 0
        val agenda = Agenda(FixedClock)
        agenda.plan("water the plants", 2)

        FixedClock.day = 2

        assertEquals(listOf("water the plants"), agenda.today())
    }
}
