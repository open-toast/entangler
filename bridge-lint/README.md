# Lint bridge

Runs lint's command-line flow for one Kotlin file while retaining the UAST compiler environment for its classpath. The stock entry point disposes that environment after each run. Different environments can run concurrently; requests for one environment take turns.

`PooledMain`, in lint's package, supplies in-memory content and reuses the environment. Detectors, configuration, suppression and reporting stay in lint. The worker prepares the one-file project and reads its report. Java files use the stock entry point.

## Protocol

The bridge implements `Function<Map<String, Any?>, Map<String, Any?>>` inside lint's class loader.

| Request keys | Meaning |
|---|---|
| `args` | Lint command-line arguments |
| `environment`, `limit` | Identity of all compiler-environment inputs and number of environments to keep |
| `empty` | Existing empty directory |
| `path`, `content` | File path as the lint project lists it and proposed source |

| Reply keys | Meaning |
|---|---|
| `exit` | Lint exit code |
| `reused` | An earlier run built the environment |
| `served` | Lint analyzed the in-memory content; a reply without it must not be used |

`command=trim` with `idleMillis` and `keep` closes idle environments, then least recently used environments beyond the count; replies with `closed`. `command=count` replies with `count`.

## Checking against stock lint

`bin/entangler lint verify` runs bridge and stock entry point, logs differences and uses the stock answer. Restore `bin/entangler lint bridge` afterward. The [detekt bridge](../bridge-detekt/README.md#checking-against-stock-detekt) records the combined stock comparison and its age.

The [shared compiler helpers](../bridge-detekt/README.md#shared-compiler-helpers), compiled into this bridge too, manage session lifetimes, request-cache cleanup, rebuilt jars and event-thread checks.
