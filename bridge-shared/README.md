# Shared compiler helpers

Sources that the detekt and lint bridges both compile in. This is not a module of its own, because each bridge compiles them against its own analyzer's compiler libraries.

| Helper | What it does |
|---|---|
| `Places` | A keyed pool of compiler sessions. A session in use is never closed; idle ones are closed first, then the least recently used |
| `kotlinFile` | Makes an in-memory Kotlin file at the path the file has on disk |
| `Leftovers` | After a run, releases the request's files and the compiler caches that hold on to them |
| `RebuiltJars` | Drops cached jar listings when a jar changes, so a new session sees the classes a rebuild added |
| `EventThread` | Registers a thread that has already exited as IntelliJ's dispatch thread, which spares later runs its AWT lock checks |

`Leftovers` clears some caches through private fields, by name. If a compiler update removes one, it says so once in `var/log/worker.out` and leaves that cache to the garbage collector.
