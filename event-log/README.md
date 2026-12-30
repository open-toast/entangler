# Event log

The format of a line in the worker's event log, `events.jsonl`, recording the handling of one hook event. The [worker](../worker/README.md) writes the lines, and its report, [worker-client](../worker-client/README.md), [bench](../bench/README.md) and [regression](../regression/README.md) read them.

| Type | Holds |
|---|---|
| `LoggedEvent` | Time, session, harness, event, subagent, tool, time taken, counts, stop results, background tasks listed and released |
| `LoggedAnalysis` | File, analyzer, outcome, time taken, whether cached, finding count and the start of a failure's note. For a run that did not resolve the file's types: the classpath's origin and completeness |
| `ToldFinding` | File, analyzer, rule and line of a finding reported to the agent |
| `TasksAsked` | The Gradle tasks a shell command asked for and what the analyzers said in their place |
| `CheckTimings`, `TimedAnalysis` | The worker's reply to a timed check of one file: each analyzer's outcome, findings and times, or why the file was not checked |

`LoggedEvent.read` returns null for a line that is not an event. Missing fields read as absent; unknown fields are ignored. A line never holds a file's content.

`CheckTimings` is not a line of the log. It is here because the worker that prints it and [bench](../bench/README.md), which reads it, both depend on this module.
