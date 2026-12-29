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
import { Plugin } from "@opencode/plugin";

/** The launcher, through the link every installation is reached by. */
const LAUNCHER = join(homedir(), ".entangler", "bin", "entangle");

/** How many seconds each hook waits for the worker. */
const WAITS = {
  prompt: 15,
  "execute.before": 30,
  "execute.after": 5,
  "experimental.idle": 60,
};

/** The tools the worker is told of before they run. */
const BEFORE = ["shell", "write", "edit"];

/** What the launcher prints, in the hook format the worker replies in. */
type Reply = {
  decision?: string;
  reason?: string;
  hookSpecificOutput?: { additionalContext?: string };
};

type Told = Record<string, unknown>;

/** A session as the worker is told of one: the session a person started, the subagent in it this one is, and its directory. */
type Known = { session: string; agent?: string; cwd?: string };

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
 * keeps neither its reply nor OpenCode waiting.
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
 * Tells the worker of `event` in the session `known` through the launcher and gives its reply. A launcher that is not
 * there, fails, prints no JSON object or takes longer than `seconds` gives an empty reply.
 */
function ask(known: Known, seconds: number, event: Told): Promise<Reply> {
  return new Promise((resolve) => {
    let printed = "";
    let timer: ReturnType<typeof setTimeout> | undefined;
    const answer = (reply: Reply) => {
      clearTimeout(timer);
      resolve(reply);
    };
    try {
      const told = { ...event, session_id: known.session, agent_id: known.agent, cwd: known.cwd };
      const child = spawn(LAUNCHER, ["hook", "opencode"], { cwd: known.cwd, stdio: ["pipe", "pipe", "ignore"], detached: true });
      timer = setTimeout(() => {
        abandon(child);
        answer({});
      }, seconds * 1000);
      child.on("error", () => answer({}));
      child.on("close", () => answer(read(printed)));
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
function call(name: string, input: { tool: string; id: string; input: unknown }): Told {
  return { hook_event_name: name, tool_name: input.tool, tool_input: input.input, tool_use_id: input.id };
}

/** What still runs in the background of a session that wants to end, as the worker reads it. */
function running(background: ReadonlyArray<Record<string, unknown>>): Told[] {
  return background.map((work) => ({
    id: work.childSessionID ?? work.shellID ?? work.jobID ?? work.path,
    type: work.kind,
    status: "running",
  }));
}

/** `handler`, which does nothing more when it throws, so that OpenCode goes on as it would without this plugin. */
function quiet<I>(handler: (input: I) => Promise<void>) {
  return async (input: I): Promise<void> => {
    try {
      await handler(input);
    } catch {
      return;
    }
  };
}

export default Plugin.define({
  id: "entangler",
  async setup(ctx) {
    const sessions = new Map<string, Known>();
    const started = new Set<string>();
    const continued = new Set<string>();
    const kept = new Map<string, string[]>();

    /** The session with the id `id`, which is a subagent when another session started it. */
    const known = async (id: string): Promise<Known> => {
      const found = sessions.get(id);
      if (found !== undefined) {
        return found;
      }
      const info = await ctx.session.get({ sessionID: id });
      const cwd = info.location?.directory;
      const parent = info.parentID;
      const session: Known = typeof parent === "string" ? { session: (await known(parent)).session, agent: id, cwd } : { session: id, cwd };
      sessions.set(id, session);
      return session;
    };

    /** Keeps `text` for the model to read at the next step of the session with the id `id`. */
    const keep = (id: string, text: string | undefined) => {
      if (text !== undefined) {
        kept.set(id, [...(kept.get(id) ?? []), text]);
      }
    };

    await ctx.session.hook(
      "prompt",
      quiet(async (input) => {
        const session = await known(input.sessionID);
        if (session.agent !== undefined) {
          return;
        }
        continued.delete(input.sessionID);
        if (!started.has(input.sessionID)) {
          started.add(input.sessionID);
          keep(input.sessionID, said(await ask(session, WAITS.prompt, { hook_event_name: "SessionStart" })));
        }
        keep(input.sessionID, said(await ask(session, WAITS.prompt, { hook_event_name: "UserPromptSubmit" })));
      }),
    );

    await ctx.session.hook(
      "experimental.step",
      quiet(async (input) => {
        const told = kept.get(input.sessionID);
        if (told !== undefined) {
          kept.delete(input.sessionID);
          input.messages.push({ text: told.join("\n\n") });
        }
      }),
    );

    await ctx.tool.hook(
      "execute.before",
      quiet(async (input) => {
        if (BEFORE.includes(input.tool)) {
          await ask(await known(input.sessionID), WAITS["execute.before"], call("PreToolUse", input));
        }
      }),
    );

    await ctx.tool.hook(
      "execute.after",
      quiet(async (input) => {
        const told = said(await ask(await known(input.sessionID), WAITS["execute.after"], call("PostToolUse", input)));
        if (told === undefined) {
          return;
        }
        const content = input.status === "completed" ? input.result.content : undefined;
        if (input.status !== "completed" || content === undefined) {
          keep(input.sessionID, told);
          return;
        }
        const parts = typeof content === "string" ? [{ type: "text" as const, text: content }] : content;
        input.result = { ...input.result, content: [...parts, { type: "text" as const, text: told }] };
      }),
    );

    await ctx.session.hook(
      "experimental.idle",
      quiet(async (input) => {
        const session = await known(input.sessionID);
        const held = continued.has(input.sessionID);
        const reply = await ask(session, WAITS["experimental.idle"], {
          hook_event_name: session.agent === undefined ? "Stop" : "SubagentStop",
          stop_hook_active: held,
          background_tasks: running(input.background),
        });
        if (held || reply.decision !== "block" || typeof reply.reason !== "string") {
          return;
        }
        continued.add(input.sessionID);
        await ctx.session.synthetic({ sessionID: input.sessionID, text: reply.reason });
      }),
    );
  },
});
