# Detekt bridge

Runs detekt's analyzer on in-memory files, retaining configuration, plugin loaders and, for type resolution, compiler sessions. The stock entry point builds its analysis environment per invocation. Rules, suppression, path filters and baseline matching remain detekt's own code.

Syntax-only setups can serve overlapping requests; type-aware requests for one setup take turns. Compiler diagnostics are collected on every typed run to gate lint's findings. The sealed-inheritor error caused by analyzing one file beside its compiled module is ignored.

## Protocol

The bridge implements `Bridge`, a `Function` from a `Request` to a `Reply`, inside detekt's class loader. Both are `Map<String, Any?>` with values of JDK types, the only classes the worker and a bridge share.

| Request keys | Meaning |
|---|---|
| `setup`, `limit`, `full` | Setup identity, number of setups of this kind to keep, type-resolution mode |
| `basePath`, `relPath`, `content` | Repository root, relative file path, proposed source |
| `configs`, `buildUponDefaultConfig` | Configuration paths and whether to merge defaults |
| `plugins`, `pluginsName` | Rule jars and a name for their contents |
| `classpath`, `friends`, `jvmTarget` | Compiler dependencies, friend paths and target |
| `context` | Pairs of relative path and content the target may refer to |
| `baseline` | Baseline path |

| Reply keys | Meaning |
|---|---|
| `issues` | Rule, message, line, column, severity and suppressed status |
| `errors` | Line, column and message for each compiler error in the file |
| `reused` | An earlier request built this setup |

`command=trim` with `full`, `idleMillis` and `keep` closes idle setups, then least recently used setups beyond the count; replies with `closed`. `command=count` with `full` replies with `count`.

## Checking against stock detekt

`bin/entangle verify <file>...` runs the stock entry point and the bridge on each file, in the kept session's turn, and prints the stock answer with `verified` or the difference. `regression/shell_session.py` does this for a file with problems and the same file without. The recorded stock comparisons, not rerun on the latest build, agreed on 179 of 180 results across lint and both detekt modes on 60 files, and 119 of 120 in an older worktree. The difference in each comparison was the intentional sealed-inheritor exception.

## Shared compiler helpers

These sources in `bridge-shared` are compiled into both detekt and lint bridges so each operates inside its analyzer's class loader.

| Helper | Purpose |
|---|---|
| `Places` | Keyed pool with atomic acquisition/removal, user counts, idle closure and least-recently-used eviction; an in-use session cannot be removed underneath a request |
| `Leftovers` | Clear request files and compiler caches after analysis so soft references do not retain every edit; unavailable private fields are reported once |
| `RebuiltJars` | Drop cached jar entry lists after modification times change so a new session sees added classes as well as changed ones |
| `EventThread` | Register a thread that immediately retires as IntelliJ's event dispatch thread; later analysis-thread checks avoid JVM-wide AWT locks |
