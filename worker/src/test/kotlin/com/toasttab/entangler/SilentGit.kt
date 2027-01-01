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

package com.toasttab.entangler

import com.toasttab.entangler.analyzer.api.Printed
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.workspace.GIT
import com.toasttab.entangler.workspace.Git
import java.io.IOException

internal val UNANSWERING =
    listOf<() -> Printed>(
        { Printed(TIMED_OUT, ByteArray(0), "") },
        { throw IOException("Cannot run program \"git\": error=23, Too many open files in system") },
    )

internal fun silentOn(command: String, silent: () -> Printed): Git =
    Git { root, arguments, environment, input -> if (command in arguments) silent() else GIT.run(root, arguments, environment, input) }
