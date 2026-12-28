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

package com.example.todo

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlin.contracts.contract

/** A task as the screen keeps it across a restart. */
@Parcelize
data class SavedTask(
    val title: String,
    val done: Boolean,
) : Parcelable {
    /** The title, marked when the task is done. */
    fun marked(): String = if (done) "$title (done)" else title
}

/** Whether [task] is there and still to do. */
fun open(task: SavedTask?): Boolean {
    contract { returns(true) implies (task != null) }
    return task != null && !task.done
}
