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

package com.toasttab.entangler.session

import java.util.concurrent.ConcurrentHashMap

internal enum class Once {
    STANDING,

    UNCONFIGURED,

    UNCHECKED,

    OTHERS,

    REVIEWED,
}

internal enum class Mark {
    UNANALYZED,

    UNFINISHED,

    SPARED,
}

internal class Ledger {
    private val told = ConcurrentHashMap.newKeySet<Triple<String?, Once, String>>()

    fun first(actor: String?, kind: Once, key: String): Boolean =
        told.add(Triple(actor, kind, key))

    fun forget(actor: String?, kind: Once, key: String) {
        told.remove(Triple(actor, kind, key))
    }

    fun said(actor: String?, kind: Once, key: String): Boolean =
        told.contains(Triple(actor, kind, key))

    fun forget(actor: String) {
        told.removeIf { it.first == actor }
    }
}
