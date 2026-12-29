# OpenCode harness

`OpenCode` implements [Harness](../harness-api/README.md) through `HookHarness` for [OpenCode](https://opencode.ai), the coding agent, and registers through `META-INF/services`. OpenCode has no hooks to configure. It loads plugins, so what is installed is the plugin [`entangler.ts`](src/main/resources/com/toasttab/entangler/harness/opencode/entangler.ts), which runs the launcher for each hook below with a payload in the hook format and gives the model what the launcher prints.

| OpenCode hook | Moment | Transport | Timeout |
|---|---|---|---|
| `session.hook("prompt")`, the first one the plugin sees for a session | Session start | Launcher | 15 s |
| `session.hook("prompt")` | Prompt | Launcher | 15 s |
| `tool.hook("execute.before")` for `shell`, `write`, `edit` | Before a tool call | Launcher | 30 s |
| `tool.hook("execute.after")` for every tool | After a tool call | Launcher | 5 s |
| `session.hook("experimental.idle")` of a session a person started | Stop | Launcher | 60 s |
| `session.hook("experimental.idle")` of a session another session started | Subagent stop | Launcher | 60 s |

OpenCode has no hook for a session's start, so the plugin tells the start before the first prompt it sees for a session. That is once for each server the session is prompted on: a session continued on a server started later is told as started again. OpenCode runs `experimental.idle` when a session finishes model work with no input pending, and not after an interruption or a failure, so those tell no stop. A launcher that is missing, fails, prints no JSON object or outlasts its timeout is an empty reply, and OpenCode goes on as it would without the plugin. A launcher that outlasts its timeout is ended with the processes it started.

| Payload field | From |
|---|---|
| `hook_event_name` | The moment, as Claude Code names it |
| `session_id` | `sessionID`, or for a subagent the id of the session a person started, found by following `parentID` |
| `agent_id` | `sessionID` of a session that has a `parentID`, and absent otherwise |
| `cwd` | `location.directory` of the session, from `session.get` |
| `tool_name`, `tool_input` | `tool` and `input`: `shell` reads `command` and `workdir`; `read` reads `path`; `write` reads `path`, `content`; `edit` reads `path`, `oldString`, `newString`, `replaceAll` |
| `tool_use_id` | `id`, which marks a tool call so that one told twice, as by a plugin loaded from two places, is answered once |
| `stop_hook_active` | Whether the plugin already continued the session since its last prompt |
| `background_tasks` | `background` of the idle hook: each `kind` as the `type`, with the id of the subagent's session, the shell, the job or the file's path, all `running` |

| Moment | What the plugin does with the reply |
|---|---|
| Session start, prompt | Keeps `additionalContext` for the session's next step |
| A model step, `session.hook("experimental.step")` | Adds what it kept to the step's `messages`, which the model reads as a user message and the transcript does not show |
| Before a tool call | Nothing. OpenCode gives the model nothing to read there, so the worker tells nothing then and tells it after the call |
| After a tool call | Adds `additionalContext` to the result's `content` as a text part. For a call that failed, or a result with no `content`, keeps it for the session's next step |
| Stop, subagent stop | On `decision: block`, sends the `reason` to the session with `session.synthetic`, which OpenCode runs in place of going idle, once for a prompt |

A `systemMessage` is not shown: a server plugin has no way to show the person a line. A `shell` call that names an absolute `workdir` runs there, and one that names a relative one is taken to run in the session's directory. An `edit` is taken to replace the first `oldString` in the file, or every one with `replaceAll`. OpenCode refuses an edit whose `oldString` is in the file more than once without `replaceAll`, and the file is read once a call has run. Tools that are not listed above, among them `execute`, OpenCode's code mode, are told after they run, with no file.

## Subagents

OpenCode's `subagent` tool starts a session of its own for the subagent, whose `parentID` is the session that called the tool, and returns while the subagent works in the background. The subagent's hooks carry its own `sessionID` and nothing of its parent, so the plugin asks `session.get` for the `parentID`, up to the session a person started, and remembers the answer. A subagent's tool calls are then told in that session with the subagent's session id as `agent_id`, its idle is a subagent stop, and a held one continues the subagent. Its prompt, which the `subagent` tool writes, is told as neither a start nor a prompt. The session that started it lists it in `background_tasks` when it goes idle while the subagent is at work, and OpenCode wakes that session when the subagent ends.

## Installation

`install` writes the plugin to `~/.config/opencode/plugins/entangler.ts`, where OpenCode finds it for every project. The file's first line marks it as entangler's. One at that path with another first line is left alone, and `install` says so. A server that is already running loads the plugin when it is restarted. An OpenCode whose configuration directory is elsewhere (`OPENCODE_CONFIG_DIR`) loads the plugin once it is copied or linked into that directory's `plugins/`. See [installation](../README.md#install) and [settings locations](../bin/README.md#state-on-disk).

OpenCode runs no hooks from another harness's settings and gives the launcher no variable of its own, so the harness has no `Setup.given`.

## What was checked

Checked against OpenCode 2.6.6 with llmposter answering in a model's place, each by a fixture that answers only a request carrying the text:

- What the launcher prints at session start and at the prompt is in the first request to the model.
- What it prints after a tool call is in that call's `tool_result` in the next request.
- A held stop sends another request that carries the reason, and the stop after it says `stop_hook_active`.
- A held subagent stop does the same in the subagent's session.

Not checked: a model other than llmposter's stand-in, the terminal and desktop interfaces, and a session on OpenCode's background service, which were run only through `opencode run --standalone`.
