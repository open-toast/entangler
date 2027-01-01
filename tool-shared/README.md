# Shared compiler helpers

The tool halves of [detekt](../analyzer-detekt/README.md) and [lint](../analyzer-lint/README.md) compile these sources against their own compiler libraries. This directory is not a Gradle module.

| Helper | Contract |
|---|---|
| `Places` | Pool sessions by key; evict unused sessions by idle time or least recent use; defer disposal of evicted sessions until their last user finishes |
| `kotlinFile` | Create an in-memory Kotlin file using its disk path, normalize line endings, remove a leading byte order mark and resolve references from the module's other supplied source files before using compiled classes. Given a `ParsedFiles`, use the file made for an earlier call for a supplied source whose text equals the text that file was made from, and drop the files the call does not name |
| `Leftovers` | Clear compiler caches between requests while analysis is idle in the project, and report whether everything was cleared |
| `RebuiltJars` | Invalidate cached jar listings when classpath jar timestamps change, or when a tool half says an environment was built that did not hold a jar as it is |
| `unread` | Say why a compiler environment that has just been built cannot answer for its classpath: the first jar it does not hold as the jar file system has it now |
| `copies`, `Learned` | Say which references of a file resolved to the compiled copy of a file read as source with it, from the compiler's own record of the class it read each declaration from, and keep the copies found by the source file each is a copy of |
| `Superseded` | Keep classes from what a compiler environment's libraries are searched through: the classes a caller names in the class directories, and the copies a reference was seen to resolve to wherever the classpath has them. Say when an environment that has resolved against a class it is now to hide must be built again, and when the compiler keeps its libraries' search scope where it is not found |
| `EventThread` | Register a retired thread as IntelliJ's dispatch thread |
| `PlatformEnd` | Shut down the IntelliJ platform's scheduler threads and low-memory listener when a class loader's last tool half closes, so the JVM can unload the class loader |

`Leftovers` finds the compiler's caches by name. It knows the session cache in both packages the compiler has had it in, and takes a compiler that declares no light class cache to have none to clear. If a cache is under no name it knows, the tool half closes the session after each request instead of keeping it, and `worker.out` says so once for each compiler version. See [logs](../bin/README.md#state-on-disk).

`RebuiltJars` and `EventThread` write one warning to `worker.out` when the platform member they reach is missing.

If the platform cannot be shut down or its threads outlast five seconds, `PlatformEnd` writes one line to `worker.out` naming what keeps the closed class loader's classes loaded.
