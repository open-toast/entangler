package com.example.todo

import androidx.annotation.VisibleForTesting

/** Counts the reminders the app has shown. */
class Reminders {
    /** How many reminders were shown. */
    var shown = 0
        private set

    /** Counts one more reminder. */
    fun show() {
        shown++
    }

    /** Forgets the count, for a test to start from none. */
    @VisibleForTesting
    fun reset() {
        shown = 0
    }
}
