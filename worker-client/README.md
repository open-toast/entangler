# Worker client

Shared utilities for [bench](../bench/README.md), [evals](../evals/README.md) and [regression](../regression/README.md). This module has no dependencies on other repository modules.

| API | Contract |
|---|---|
| `Installation` | Locate a launcher and discover its socket, event log and port through `entangle where` |
| `Worker` | Send socket requests, invoke launcher commands, start a worker and read session events |
| `run`, `Ran`, `TimedOut` | Run commands with optional input, environment replacement, timeout and merged output; return exit status and output |
| Agent helpers | Build headless Claude Code and Codex commands |
| File and fixture helpers | Manage files and create repositories from the regression app |
| Number and table helpers | Format command reports |

`Worker.ask` requires a running worker. `Worker.requireTelling` starts it and refuses mode `off`. A process timeout forcibly ends the process and throws `TimedOut`.
