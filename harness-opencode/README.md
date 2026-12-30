# OpenCode harness

`OpenCode` implements [Harness](../harness-api/README.md) through `HookHarness` for [OpenCode](https://opencode.ai), the coding agent. OpenCode loads plugins rather than configured hooks. The installed plugin, [`entangler.ts`](src/main/resources/com/toasttab/entangler/harness/opencode/entangler.ts), runs the launcher for each hook below with a hook payload and passes its output to the model.

| OpenCode hook | Moment | Transport | Timeout |
|---|---|---|---|
| `session.hook("prompt")`, the first prompt the plugin receives for a session | Session start | Launcher | 15 s |
| `session.hook("prompt")` | Prompt | Launcher | 15 s |
| `tool.hook("execute.before")` for `shell`, `write`, `edit` | Before a tool call | Launcher | 30 s |
| `tool.hook("execute.after")` for every tool | After a tool call | Launcher | 5 s |
| `session.hook("experimental.idle")` for a user-started session | Stop | Launcher | 60 s |
| `session.hook("experimental.idle")` for a session started by another session | Subagent stop | Launcher | 60 s |

OpenCode has no session-start hook, so the plugin reports a start before the first prompt it receives for a session. Each server reports this independently: resuming a session on a server started later reports another start. OpenCode runs `experimental.idle` when a session finishes model work with no input pending. Interrupted and failed runs report no stop. If the launcher is missing, fails, prints no JSON object or exceeds its timeout, OpenCode treats the reply as empty and continues as it would without the plugin. On timeout, the plugin terminates the launcher and its child processes.

| Payload field | From |
|---|---|
| `hook_event_name` | The Claude Code event name for the moment |
| `session_id` | `sessionID`, or for a subagent, the root session ID found by following `parentID` to the user-started session |
| `agent_id` | `sessionID` of a session that has a `parentID`, and absent otherwise |
| `cwd` | `location.directory` of the session, from `session.get` |
| `tool_name`, `tool_input` | `tool` and `input`: `shell` reads `command` and `workdir`; `read` reads `path`; `write` reads `path`, `content`; `edit` reads `path`, `oldString`, `newString`, `replaceAll` |
| `tool_use_id` | `id`. The worker uses this to answer once for duplicate tool calls, such as those reported by a plugin loaded from two places |
| `stop_hook_active` | Whether the plugin already continued the session since its last prompt |
| `background_tasks` | `background` of the idle hook: each `kind` as the `type`, with the id of the subagent's session, the shell, the job or the file's path, all `running` |

| Moment | What the plugin does with the reply |
|---|---|
| Session start, prompt | Keeps `additionalContext` for the session's next step |
| A model step, `session.hook("experimental.step")` | Adds the saved context to the step's `messages`. The model reads it as a user message; the transcript does not show it |
| Before a tool call | Nothing. OpenCode gives the model no context here, so the worker defers its response until after the call |
| After a tool call | Adds `additionalContext` to the result's `content` as a text part. For a call that failed, or a result with no `content`, keeps it for the session's next step |
| Stop, subagent stop | On `decision: block`, sends the `reason` to the session with `session.synthetic` so OpenCode continues instead of going idle. Does this once per prompt |

The plugin omits `systemMessage` because server plugins cannot display messages to the user. The worker interprets tool calls as follows:

- A `shell` call with an absolute `workdir` runs in that directory. With a relative `workdir`, the worker assumes the call runs in the session's directory.
- An `edit` replaces the first occurrence of `oldString`, or all occurrences with `replaceAll`. OpenCode refuses an edit if `oldString` appears more than once without enabling `replaceAll`. The worker reads the file after the call.
- The plugin reports tools not listed above, including `execute`, OpenCode's code mode, after they run, without file paths.

## Subagents

OpenCode's `subagent` tool starts a separate session for the subagent and sets its `parentID` to the calling session's ID. The tool returns while the subagent works in the background. The subagent's hooks carry its own `sessionID` without parent information. The plugin follows `parentID` through `session.get` to the user-started session and caches the result. It reports the subagent's tool calls in that root session with the subagent's session id as `agent_id`. The plugin reports an idle event as a subagent stop. The subagent continues when the worker holds its stop. The prompt written by the `subagent` tool produces neither a start nor a prompt event. If the parent session goes idle while the subagent is running, it lists the subagent in `background_tasks`. OpenCode wakes the parent when the subagent ends.

## Installation

`install` writes the plugin to `~/.config/opencode/plugins/entangler.ts`, where OpenCode finds it for every project. The file's first line marks it as entangler's. If a file at that path has a different first line, `install` leaves it untouched and reports the mismatch. Restart a running server to load the plugin. If you use a different configuration directory (`OPENCODE_CONFIG_DIR`), copy or link the plugin into that directory's `plugins/` so OpenCode can load it. See [installation](../README.md#install) and [settings locations](../bin/README.md#state-on-disk).

OpenCode runs no hooks from another harness's settings and passes no harness-specific environment variable to the launcher, so the harness has no `Setup.given`.

## What was checked

Checked against OpenCode 2.6.6 using llmposter as the model. Each fixture answers only requests containing the expected text:

- The first request to the model includes the launcher's output from session start and the prompt.
- The next request includes the launcher's output after a tool call in that call's `tool_result`.
- A held stop sends another request containing the reason, and the next stop sets `stop_hook_active`.
- A held subagent stop does the same in the subagent's session.

These checks ran only through `opencode run --standalone`. They did not cover:

- A model other than llmposter's stand-in.
- The terminal and desktop interfaces.
- A session on OpenCode's background service.
