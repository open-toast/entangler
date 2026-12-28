# Harness API

| Type | Contract |
|---|---|
| `Harness` | Name, title, installation setup, payload parsing and reply rendering |
| `Event`, `Moment` | Session, actor, working directory, tool, changed/read paths, proposed content and stop state |
| `Answer` | Agent advice, stop hold and a notice for the person using the harness |
| `Setup`, `Hook`, `Server` | Settings location, event handlers, timeouts and optional MCP registration |

`HookHarness` parses the shared JSON hook format. `agent_id` identifies a subagent; `background_tasks` identifies running subagents. Replies use `hookSpecificOutput.additionalContext`; holds use `decision: block` unless `holdsWithContext` is enabled. `NOTHING` is `{}`.

To add a harness:

1. Implement `Harness`, directly or through `HookHarness`.
2. Register the class in `META-INF/services/com.toasttab.entangler.harness.Harness`.
3. Add the module to the worker's `runtimeOnly` dependencies, or put its jar in the installation's [`extensions/`](../extensions/README.md).

`Main` discovers harnesses with `ServiceLoader`. MCP selects the first harness whose setup includes an MCP tool handler. `Setup.tellsEveryCall` is true when an after-tool hook has no matcher.
