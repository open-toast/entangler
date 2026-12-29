# Harness API

| Type | Contract |
|---|---|
| `Harness` | Name, title, installation setup, payload reading, reply rendering, and whether the agent reads a reply before a tool call |
| `HookPayload`, `BackgroundTask` | What a hook sends: event, session, subagent, directory, tool name and input, stop state and background tasks, and the whole object as `raw` for a harness whose format is its own |
| `ToolCall`, `Replacement` | What a tool call does: a shell command, a read, a write, replacements, an unpredicted change, or nothing the worker follows |
| `HookReply`, `HookOutput` | What a hook prints |
| `Event`, `Moment` | Session, actor, working directory, tool, changed/read paths, proposed content, stop state, what the tool printed and a mark that tells the event from the same one told again |
| `Answer` | Agent advice, stop hold and a notice for the person using the harness |
| `Setup`, `Hook`, `Layout`, `Server` | Settings location and layout, event handlers with the harness's name for each event, timeouts, optional MCP registration, and the content of a file that is installed whole |

`HookHarness` turns a `HookPayload` into an `Event`. A subclass implements `call(tool, input)`, which decodes the tool's input with `decode` and a `@Serializable` class of its own, or with `shell`, `read`, `write`, `edit` and `multiEdit` for inputs shaped like Claude Code's. The input is a `JsonObject` that the harness passes along and decodes, which needs no `@Suppress`: [`NoRawJson`](../buildSrc/README.md#json-trees) reports reading into the tree, not carrying it. A payload with a field of the wrong type is no event, and a tool input of the wrong shape is a call that changes nothing. `agent_id` identifies a subagent; `background_tasks` identifies running subagents. Replies use `hookSpecificOutput.additionalContext`; holds use `decision: block` unless `holdsWithContext` is enabled. `NOTHING` is `{}`.

To add a harness:

1. Implement `Harness`, directly or through `HookHarness`.
2. Register the class in `META-INF/services/com.toasttab.entangler.harness.Harness`.
3. Add the module to the worker's `runtimeOnly` dependencies, or put its jar in the installation's [`extensions/`](../extensions/README.md).

A harness may run the command hooks in another harness's settings beside its own. No harness names another: `Setup.given` is the environment variables a harness gives the hooks it runs, taken from its `Command` handlers. The worker writes them to `given` beside its socket when it starts, each with its harness, and the launcher says nothing for a hook of any other harness where one is set. The session is then told to the worker once, by the harness that runs it, and no installed hook names anything of another harness. A session one harness starts from a shell command of another is not given those variables and is a session of its own.

A `Setup` says how a harness is installed by its `Layout`:

| Layout | What `install` writes | What `uninstall` removes |
|---|---|---|
| `BY_EVENT` | A handler for each hook, in groups under the hook's event in the JSON settings file | The handlers, and the file when it is this tool's own and holds nothing else |
| `BY_NAME` | The hooks as the set named `entangler` in a JSON file that names its sets | The set, and the file likewise |
| `WHOLE` | `Setup.content` as the file, for a harness that loads code in place of hook settings. The hooks are what that code does and are not written | The file |

A `WHOLE` file is this tool's when its first line is the first line of `Setup.content`, so that line is a comment that says so and does not change between versions. `install` and `reinstall` write such a file again. A file at that path with another first line is left alone, and `install` says so. The content names the launcher as `~/.entangler/bin/entangle` and nothing of the installation.

`Main` discovers harnesses with `ServiceLoader`. MCP selects the first harness whose setup includes an MCP tool handler. `Setup.tellsEveryCall` is true when an after-tool hook has no matcher.

The module's test fixtures hold `await`, the one helper a test of any module waits for another thread or process with.
