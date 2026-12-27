# Shared compiler helpers

The detekt and lint bridges compile these sources against their own compiler libraries. This directory is not a Gradle module.

| Helper | Responsibility |
|---|---|
| `Places` | Pool sessions by key, close unused sessions by idle time or least recent use, and keep sessions in use open |
| `kotlinFile` | Create an in-memory Kotlin file at its disk path, normalizing line endings and removing a leading byte order mark |
| `Leftovers` | Clear compiler caches that retain a finished request's files |
| `RebuiltJars` | Drop cached jar listings after a jar changes |
| `EventThread` | Register a retired thread as IntelliJ's dispatch thread to avoid AWT lock checks |

Some `Leftovers` caches are reached by private field name. A compiler version without one produces a warning once in `worker.out`, in the [log directory](../bin/README.md#state-on-disk); that cache is left for garbage collection.
