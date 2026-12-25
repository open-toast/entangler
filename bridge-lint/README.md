# Lint bridge

Runs lint's command-line flow for one Kotlin file while retaining its UAST compiler environment. Different environments run concurrently; each environment serializes its requests.

`PooledMain` lives in lint's package to extend its package-private client. It supplies in-memory content and preserves the environment while leaving argument parsing, detectors, configuration, suppression and reporting to lint. The worker prepares a one-file project and reads lint's report. Java uses the stock entry point.

## Protocol

Uses the [shared bridge contract](../worker/README.md#analyzer-isolation-and-bridge-contract) inside lint's class loader.

| Request keys | Values |
|---|---|
| `args` | Lint arguments (`List<String>`) |
| `environment`, `limit` | Compiler-environment ID (`String`) and retention limit (`Int`) |
| `empty` | Path to an existing empty directory (`String`) |
| `path`, `content` | File path listed in the lint project and source (`String`) |

| Reply keys | Values |
|---|---|
| `exit` | Lint exit code (`Int`) |
| `reused` | An earlier run built the environment (`Boolean`) |
| `served` | Lint analyzed the in-memory content (`Boolean`); the worker rejects a reply unless true |

`command=trim`, `idleMillis: Long` and `keep: Int` close idle environments, then least recently used entries beyond the limit, returning `closed: Int`. `command=count` returns `count: Int`.

## Checking against stock lint

[`verify`](../docs/operating.md#commands) compares this bridge with stock lint. [Shared compiler helpers](../bridge-detekt/README.md#shared-compiler-helpers) manage lifetimes, request cleanup, rebuilt jars and dispatch-thread checks.
