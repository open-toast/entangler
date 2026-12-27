# Worker client

What the [bench](../bench/README.md), [evals](../evals/README.md) and [regression](../regression/README.md) commands share to reach a running worker from outside it, and to run the commands and copy the files they need.

| File | What it holds |
|---|---|
| `Installation.kt` | An entangler checkout: its launcher, socket, event log and port file, found from the directory a program was built in |
| `Worker.kt` | Requests over the worker's socket, the launcher's commands, the events the worker logged for a session, the session a harness's events name, and accessors for the JSON in them |
| `Processes.kt` | Running a command with its input and environment, in a directory and within a time limit, with its errors apart from its output or merged into it |
| `Files.kt` | Copying and deleting a directory tree, and finding the Android SDK |

Nothing here is part of the worker: the module depends on no other module of the build.
