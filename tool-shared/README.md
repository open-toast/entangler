# Shared compiler helpers

The tool halves of [detekt](../analyzer-detekt/README.md) and [lint](../analyzer-lint/README.md) compile these sources against their own compiler libraries. This directory is not a Gradle module.

| Helper | Contract |
|---|---|
| `Places` | Pool sessions by key; evict unused sessions by idle time or least recent use; defer disposal of dropped sessions until their last user leaves |
| `kotlinFile` | Create in-memory Kotlin content at its disk path, normalize line endings, remove a leading byte order mark and resolve the other supplied files of the module ahead of compiled classes |
| `Leftovers` | Clear compiler caches between requests while analysis is idle in the project |
| `RebuiltJars` | Invalidate cached jar listings when classpath jar timestamps change |
| `EventThread` | Register a retired thread as IntelliJ's dispatch thread |

Missing private cache fields produce one warning per cache in `worker.out`; the affected cache remains uncleared. See [logs](../bin/README.md#state-on-disk).
