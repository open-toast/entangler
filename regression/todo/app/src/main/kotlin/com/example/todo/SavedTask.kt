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
