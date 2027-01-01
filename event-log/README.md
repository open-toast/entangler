# Event log

This module defines the format of each line in the worker's event log, `events.jsonl`. Each line records how the worker handled one hook event. The [worker](../worker/README.md) writes the log. Its report command, [worker-client](../worker-client/README.md), [bench](../bench/README.md) and [regression](../regression/README.md) read it.

| Type | Contents |
|---|---|
| `LoggedEvent` | Time, session, harness, event, subagent, tool, the checkouts the event's agent worked in, time taken, counts, stop results, background tasks listed and released, rules the agent was told an analyzer cannot check, and what the reply was: whether the agent reads it (`heard`), whether it was ready only after the harness stopped waiting (`unsent`), whether a stop had already been held once (`held`), the kinds of line such a stop left to the next reply (`carried`), the kinds of line a hold carried (`hold`) and the kinds of message any other reply carried (`notices`) |
| `LoggedAnalysis` | File, analyzer, outcome, time taken, whether cached, finding count and the start of a failure's note. For a run that did not resolve the file's types: the classpath's origin and completeness |
| `StopSteps` | For a stop: the time its scans, wiring reads, planning, sync wait and analysis wait took, in microseconds, and how many files it answered for. With the entry's `replanned` count these explain a slow stop |
| `ToldFinding` | File, analyzer, rule and line of a finding reported to the agent |
| `TasksAsked` | The Gradle tasks requested by a shell command and the analyzer results returned instead |
| `CheckTimings`, `TimedAnalysis` | The worker's reply to a timed check of one file: each analyzer's outcome, findings and times, or why the file was not checked |

`LoggedEvent.read` returns null for a line that is not an event. The reader treats missing fields as absent and ignores unknown fields. Log lines never contain file content.

The log does not contain `CheckTimings` entries.
