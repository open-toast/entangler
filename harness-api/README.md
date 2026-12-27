# Harness API

The worker's harness contract: `Harness`, session `Moment` and `Event`, reply `Answer`, and installation `Setup`, `Hook`, handler kinds and `Server`. `NOTHING` is the empty hook reply. `HookHarness` reads and renders the hook format shared by Claude Code and Codex: `agent_id` names a subagent, `background_tasks` lists the ones still running, and a hold is printed as `decision: block` or, for a harness that sets `holdsWithContext`, as `additionalContext`.

A new harness implements `event(payload)`, `reply(event, answer)` and `setup`, with a name and title. Register its class in `META-INF/services/com.toasttab.entangler.harness.Harness` and add its module to the worker's `runtimeOnly` dependencies. `Main` discovers it with `ServiceLoader`; worker sources compile against this API only. MCP calls currently select the first harness whose setup uses MCP.
