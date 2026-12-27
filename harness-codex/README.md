# Codex harness

`Codex` implements [Harness](../harness-api/README.md) over `HookHarness`. It identifies files in `apply_patch` without applying the patch ahead of time. Its setup uses the launcher for session start and MCP for the remaining hooks, with tool events for shell commands and patches only. A held stop is printed as `decision: block` with the reason, which Codex continues on. Its hooks pass no subagent id and none fires when a subagent ends.

The module registers `Codex` in `META-INF/services/com.toasttab.entangler.harness.Harness`. A new harness supplies its own payload, reply and setup contract. Installation and trust instructions are in [bin](../bin/README.md#state-on-disk) and [Install](../README.md#install).
