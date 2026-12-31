# Shared compiler helpers

The tool halves of [detekt](../analyzer-detekt/README.md) and [lint](../analyzer-lint/README.md) compile these sources against their own compiler libraries. This directory is not a Gradle module.

| Helper | Contract |
|---|---|
| `Places` | Pool sessions by key; evict unused sessions by idle time or least recent use; defer disposal of evicted sessions until their last user finishes |
| `kotlinFile` | Create an in-memory Kotlin file using its disk path, normalize line endings, remove a leading byte order mark and resolve references from the module's other supplied source files before using compiled classes |
| `Leftovers` | Clear compiler caches between requests while analysis is idle in the project |
| `RebuiltJars` | Invalidate cached jar listings when classpath jar timestamps change |
| `EventThread` | Register a retired thread as IntelliJ's dispatch thread |
| `PlatformEnd` | Shut down the IntelliJ platform's scheduler threads and low-memory listener when a class loader's last tool half closes, so the JVM can unload the class loader |

If a private cache field is missing, the helper writes one warning per cache to `worker.out` and leaves that cache uncleared. See [logs](../bin/README.md#state-on-disk).

If the platform cannot be shut down or its threads outlast five seconds, `PlatformEnd` writes one line to `worker.out` naming what keeps the closed class loader's classes loaded.
