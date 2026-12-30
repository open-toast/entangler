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

package com.toasttab.entangler.client

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.parse

/**
 * Runs the command with [arguments] and prints the same output as the CLI. Returns 0 unless the command specifies
 * another exit status.
 */
fun CliktCommand.status(arguments: List<String>): Int =
    try {
        parse(arguments)
        0
    } catch (error: CliktError) {
        echoFormattedHelp(error)
        error.statusCode
    }
