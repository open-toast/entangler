# Lint bridge

Runs lint's own command-line flow on one Kotlin file and keeps its compiler environment between runs. Different environments run in parallel, and each serves one request at a time.

`PooledMain` sits in lint's package so that it can extend lint's package-private client. It hands lint the file's content from memory and keeps the environment alive. Argument parsing, detectors, configuration, suppression and reporting stay lint's. The worker writes a one-file project for each run and reads lint's report. Java files go through lint's stock entry point.

## Protocol

Requests and replies follow [bridge-protocol](../bridge-protocol/README.md).

| Request keys | Values |
|---|---|
| `args` | Lint's arguments (`List<String>`) |
| `environment`, `limit` | Compiler environment ID (`String`) and how many to keep (`Int`) |
| `empty` | Path to an existing empty directory (`String`) |
| `path`, `content` | The file's path as the lint project lists it, and its source (`String`) |

| Reply keys | Values |
|---|---|
| `exit` | Lint's exit code (`Int`) |
| `reused` | Whether an earlier run built the environment (`Boolean`) |
| `served` | Whether lint analyzed the in-memory content (`Boolean`). The worker rejects a reply where it is false |

A request with `command=trim`, `idleMillis: Long` and `keep: Int` closes idle environments, then the least recently used beyond `keep`, and replies with `closed: Int`. `command=count` replies with `count: Int`.

## Checking against stock lint

`bin/entangle verify <file>` runs the same request through stock lint and prints both answers. The compiler helpers this bridge shares with detekt are in [bridge-shared](../bridge-shared/README.md).
