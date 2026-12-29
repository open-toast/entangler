// Written by entangler's install command, which writes it again on update and removes it on uninstall. Do not edit.
/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { type ChildProcess, spawn } from "node:child_process";
import { homedir } from "node:os";
import { join } from "node:path";
import type { ExtensionAPI, ExtensionContext } from "@earendil-works/pi-coding-agent";

/** The launcher, through the link every installation is reached by. */
const LAUNCHER = join(homedir(), ".entangler", "bin", "entangle");

/** How many seconds each event waits for the worker. */
const WAITS = {
  session_start: 15,
  before_agent_start: 15,
  tool_call: 30,
  tool_result: 5,
  agent_before_settle: 60,
};

/** The tools the worker is told of before they run. */
const BEFORE = ["bash", "write", "edit"];

/** What the messages this adds to a session are called in it. */
const NAME = "entangler";

/** What the launcher prints, in the hook format the worker replies in. */
type Reply = {
  decision?: string;
  reason?: string;
  hookSpecificOutput?: { additionalContext?: string };
  systemMessage?: string;
};

type Told = Record<string, unknown>;

/** The reply `printed` holds, or an empty one when it is not a JSON object. */
function read(printed: string): Reply {
  try {
    const reply = JSON.parse(printed);
    return reply !== null && typeof reply === "object" ? reply : {};
  } catch {
    return {};
  }
}

/**
 * Ends a launcher that took too long, with the processes it started, and lets go of it, so that one that does not end
 * keeps neither its reply nor pi waiting.
 */
function abandon(child: ChildProcess) {
  try {
    if (child.pid !== undefined) {
      process.kill(-child.pid);
    }
  } catch {
    child.kill();
  }
  child.stdin?.destroy();
  child.stdout?.destroy();
  child.unref();
}

/**
 * Tells the worker of `event` through the launcher and gives its reply, having shown the person what the reply has for
 * them alone. A launcher that is not there, fails, prints no JSON object or takes longer than `seconds` gives an empty reply.
 */
function ask(ctx: ExtensionContext, seconds: number, event: Told): Promise<Reply> {
  return new Promise((resolve) => {
    let printed = "";
    let timer: ReturnType<typeof setTimeout> | undefined;
    const answer = (reply: Reply) => {
      clearTimeout(timer);
      resolve(reply);
    };
    try {
      const told = { ...event, session_id: ctx.sessionManager.getSessionId(), cwd: ctx.cwd };
      const child = spawn(LAUNCHER, ["hook", "pi"], { cwd: ctx.cwd, stdio: ["pipe", "pipe", "ignore"], detached: true });
      timer = setTimeout(() => {
        abandon(child);
        answer({});
      }, seconds * 1000);
      child.on("error", () => answer({}));
      child.on("close", () => {
        const reply = read(printed);
        if (ctx.hasUI && typeof reply.systemMessage === "string") {
          ctx.ui.notify(reply.systemMessage, "info");
        }
        answer(reply);
      });
      child.stdout.setEncoding("utf8");
      child.stdout.on("data", (chunk: string) => {
        printed += chunk;
      });
      child.stdin.on("error", () => {});
      child.stdin.end(JSON.stringify(told));
    } catch {
      answer({});
    }
  });
}

/** What `reply` has for the model to read, or nothing. */
function said(reply: Reply): string | undefined {
  const context = reply.hookSpecificOutput?.additionalContext;
  return typeof context === "string" && context !== "" ? context : undefined;
}

/** A tool call as the worker reads one. */
function call(name: string, event: { toolName: string; toolCallId: string; input: unknown }): Told {
  return { hook_event_name: name, tool_name: event.toolName, tool_input: event.input, tool_use_id: event.toolCallId };
}

/** `handler`, which answers an event with nothing when it throws, so that pi goes on as it would without this extension. */
function quiet<E, R>(handler: (event: E, ctx: ExtensionContext) => Promise<R>) {
  return async (event: E, ctx: ExtensionContext): Promise<R | undefined> => {
    try {
      return await handler(event, ctx);
    } catch {
      return undefined;
    }
  };
}

export default function (pi: ExtensionAPI) {
  let kept: string | undefined;
  let continued = false;

  pi.on(
    "session_start",
    quiet(async (_event, ctx) => {
      kept = said(await ask(ctx, WAITS.session_start, { hook_event_name: "SessionStart" }));
    }),
  );

  pi.on(
    "before_agent_start",
    quiet(async (_event, ctx) => {
      continued = false;
      const now = said(await ask(ctx, WAITS.before_agent_start, { hook_event_name: "UserPromptSubmit" }));
      const told = [kept, now].filter((text) => text !== undefined);
      kept = undefined;
      if (told.length === 0) {
        return undefined;
      }
      return { message: { customType: NAME, content: told.join("\n\n"), display: false } };
    }),
  );

  pi.on(
    "tool_call",
    quiet(async (event, ctx) => {
      if (BEFORE.includes(event.toolName)) {
        await ask(ctx, WAITS.tool_call, call("PreToolUse", event));
      }
      return undefined;
    }),
  );

  pi.on(
    "tool_result",
    quiet(async (event, ctx) => {
      const told = said(await ask(ctx, WAITS.tool_result, call("PostToolUse", event)));
      if (told === undefined) {
        return undefined;
      }
      return {
        content: [...event.content, { type: "text" as const, text: told }],
        structuredContent: event.structuredContent,
      };
    }),
  );

  pi.on(
    "agent_before_settle",
    quiet(async (event, ctx) => {
      if (event.outcome !== "completed") {
        return undefined;
      }
      const reply = await ask(ctx, WAITS.agent_before_settle, { hook_event_name: "Stop", stop_hook_active: continued });
      if (continued || reply.decision !== "block" || typeof reply.reason !== "string") {
        return undefined;
      }
      continued = true;
      return {
        entries: [
          ...event.entries,
          { type: "custom_message" as const, customType: NAME, content: reply.reason, display: false },
        ],
        continue: true,
      };
    }),
  );
}
