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

import com.toasttab.entangler.harness.await
import com.toasttab.entangler.workspace.SyncRunner
import com.toasttab.entangler.workspace.Wirings
import org.junit.jupiter.api.extension.AfterAllCallback
import org.junit.jupiter.api.extension.AfterEachCallback
import org.junit.jupiter.api.extension.ExtensionContext
import java.util.concurrent.CopyOnWriteArrayList

private val settled = CopyOnWriteArrayList<() -> Boolean>()

internal fun settleAfterEach(wirings: Wirings, runner: SyncRunner) {
    settled += { wirings.underWay() == 0 || (runner as? SyncedOnce)?.held == true }
}

/**
 * A JUnit extension that waits for each test's background syncs before cleanup. JUnit fails the test if a sync writes
 * to the temporary directory while JUnit deletes it. The service file beside `junit-platform.properties` registers
 * the extension for every test.
 */
internal class SettledSyncs :
    AfterEachCallback,
    AfterAllCallback {
    override fun afterEach(context: ExtensionContext) {
        try {
            await { settled.all { it() } }
        } finally {
            settled.removeIf { !it() }
        }
    }

    override fun afterAll(context: ExtensionContext) {
        settled.clear()
    }
}
