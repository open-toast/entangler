package com.toasttab.entangler.client

import com.github.ajalt.clikt.core.PrintMessage

/** Returns an exception that, when thrown, prints [message] to standard error and exits with status 1. */
fun refusal(message: String): PrintMessage =
    PrintMessage(message, statusCode = 1, printError = true)
