# Detekt bridge

Runs detekt on in-memory Kotlin files, retaining rules, plugin loaders and compiler setup. Rule execution, suppression, path filters and baseline matching use detekt's code.

Syntax-only setups allow overlapping requests. The caller must serialize typed requests for one setup. Typed runs collect compiler diagnostics so the worker can withhold lint findings for invalid content. `SEALED_INHERITOR_IN_DIFFERENT_MODULE` is ignored because the file is analyzed beside its compiled module.

## Protocol

Uses the [shared bridge contract](../worker/README.md#analyzer-isolation-and-bridge-contract) inside detekt's class loader.

| Request keys | Values |
|---|---|
| `setup`, `limit`, `full` | Setup ID (`String`), retained setup limit (`Int`), typed mode (`Boolean`) |
| `basePath`, `relPath`, `content` | Checkout path, relative file path and source (`String`) |
| `configs`, `buildUponDefaultConfig` | Config paths (`List<String>`) and default-config merge (`Boolean`) |
| `plugins`, `pluginsName` | Rule-jar paths (`List<String>`) and their content identity (`String`) |
| `classpath`, `friends`, `jvmTarget` | Dependency and friend paths (`List<String>`), nullable target (`String`) |
| `baseline` | Nullable baseline path (`String`) |

| Reply keys | Values |
|---|---|
| `issues` | Rows of strings: rule, message, line, column, severity, suppressed |
| `errors` | Rows of strings: line, column, compiler message |
| `reused` | Whether an earlier request built this setup (`Boolean`) |

The worker reports unsuppressed `Error` issues. Compiler errors make its result degraded. Baselines are applied per request; sibling sources are not accepted.

| Maintenance request | Reply |
|---|---|
| `command=trim`, `full`, `idleMillis: Long`, `keep: Int` | `closed: Int`; close idle setups, then least recently used setups beyond the limit |
| `command=count`, `full` | `count: Int` for that mode |

## Checking against stock detekt

[`verify`](../docs/operating.md#commands) compares the bridge with stock detekt and returns the stock answer. Typed comparisons use the setup's lane. [Local regression scripts](../regression/README.md) compare a file with findings and the same file after correction.

## Shared compiler helpers

`bridge-shared` sources compile into detekt and lint separately, against each analyzer's compiler libraries.

| Helper | Purpose |
|---|---|
| `Places` | Atomic acquisition/removal, in-use protection, idle closure and least-recently-used eviction |
| `kotlinFile` | In-memory Kotlin files at their intended paths |
| `Leftovers` | Release request files and compiler caches; report unavailable private fields once |
| `RebuiltJars` | Drop cached entry lists when jars change so new sessions see added classes |
| `EventThread` | Register a thread that immediately retires as IntelliJ's dispatch thread, avoiding later AWT-lock checks |
