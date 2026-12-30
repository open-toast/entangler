# Worker client

Shared utilities for [bench](../bench/README.md), [evals](../evals/README.md) and [regression](../regression/README.md). Its only dependency on another repository module is [event-log](../event-log/README.md).

| API | Contract |
|---|---|
| `Installation` | Locate a launcher and discover its socket, event log and port through `entangle where` |
| `Worker` | Send socket requests, invoke launcher commands, start a worker and read a session's events as `LoggedEvent`s |
| `run`, `Ran`, `TimedOut` | Run commands with optional input, environment replacement, timeout and merged output; return exit status and output |
| Agent helpers | Build headless Claude Code and Codex commands |
| File and fixture helpers | Manage files and create repositories from the regression app |
| Number and table helpers | Format command reports |

`Worker.ask` requires a running worker. It reads through the worker's end line without waiting for the connection to close. It throws if the connection closes before that line. `Worker.requireTelling` starts the worker and rejects mode `off`. A process timeout forcibly ends the process and throws `TimedOut`.
