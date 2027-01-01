# Worker

`Main.kt` connects harnesses, session tracking, scheduling and workspace models. Connections, analyses and syncs use virtual threads; compiler sessions and shadow files have exclusive locks. Commands, settings and disk state are in [bin](../bin/README.md).

## Transport: `transport`

`Main` loads [harnesses](../harness-api/README.md) with `ServiceLoader`. `Fronts` selects one by name and passes its `Event` to `Guidance`, then renders the returned `Answer` through that harness.

| Entry | Requests |
|---|---|
| Loopback HTTP | POST to `/hook/<name>` with `application/json`, `Host: localhost:<port>` or `127.0.0.1:<port>`, and no `Origin`. Invalid requests get 403 |
| Unix socket | Launcher commands and hooks, benchmark checks, and MCP connections |
| MCP | `static_analysis`, called by hooks configured to use MCP |

The socket accepts:

```text
HOOK <name>[\t<cwd>]\n<hook JSON>
CMD <words>\n
CHECK <content length in bytes> <absolute path>\n<content>
```

Prefixing any request with `ASK ` ends the reply with a line containing only the byte 0x1E. The launcher uses this prefix and treats a reply without that line as no answer.

A first byte of `{` starts an MCP connection. `CMD` words are separated by spaces before the first tab and by tabs afterwards. `CHECK` analyzes supplied content without changing the file and returns JSON with timings. A socket hook with an unknown or absent harness name gets `{}`. An unrecognized event gets `{}` and no event-log entry; hook exceptions also get `{}`.

The worker holds an installation lock, binds HTTP before the socket, and exits with a message if the port is taken. Harness setup determines which hooks use the launcher and can start a worker; see [Claude Code](../harness-claude/README.md), [Codex](../harness-codex/README.md) and [Devin](../harness-devin/README.md).

## Guidance: `session`

`Guidance` handles a session's events one at a time. `Sessions` keeps each changed file's baseline, latest analysis and reported findings. The baseline is the file's content before the session first changed it. The worker captures it before the edit, or reads it from the checkout's commit if it missed that event. For a file that already differed from the commit when the session came to the checkout, and that a shell command or an edit whose start the worker missed changed, it is what the file held then, which the worker kept. Where the baseline is not known, the file is the session's all the same and no finding in it is told as introduced: a stop is held once to say that what the file held before is not known, with the `check` command that prints every finding in it. That is so when git cannot read the commit's content at an edit whose start the worker missed, when git could not report on the checkout as the session came to it, when the file was modified between the session coming to the checkout and the worker reading what differed there, and when what the file held then was not kept, the worker keeping 8,000,000 characters of such files for a checkout. Reading a file does not set a baseline.

| Part | What it decides |
|---|---|
| `Guidance` | The order of an event's steps, its waits and its reply |
| `Ownership`, `Claims` | Which agent of a session, and which session, answers for a file |
| `Snapshot`, `Standing.kt` | What the analyses of one version of a file say, and what stands of the file: its introduced findings, or the analyzers that could not say |
| `Ending.kt` | What a stop makes of the files it answers for, given what is known of each |
| `Ledger`, `FileState` marks | What an agent was told once, and what a stop said or passed over once for a file's content |

| Event | What happens |
|---|---|
| First event in a checkout | Record its commit and the time the session first accessed it |
| Read | Start analysis in case an edit follows |
| Before an edit | Establish the baseline if needed and analyze the proposed content when the harness can supply it. A refused or failed edit does not replace the file's current state |
| After an edit | Request any needed sync, analyze the file on disk and wait up to `ENTANGLER_EDIT_WAIT_MS` for findings |
| After a shell command | Scan the command's affected checkouts for changed files in the background |
| Before a shell command | Report findings from earlier changes and ask `GradleAdvice` about analyzer tasks |
| Prompt | Report late findings and give standing advice if it was not available earlier |
| Stop | Finish any needed checkout scans, read changed files again, wait for analysis and hold the turn once if findings remain or something is not known yet |
| Subagent stop | The same for the subagent's files, scanning only a checkout its own shell command may have changed |

A reply waits only for its agent's files in the checkouts relevant to the event: those affected by a shell command, the checkout that sent the event, and the checkouts containing any named files. At the end of a turn or subagent run, it waits for all of that agent's files.

The event's thread plans analysis for the files an event edits, with the session lock released: the file is marked as the session's, with what it holds now, before the planning starts, and the plan is taken afterwards as a background plan is. Other planning of that file starts after it, and a stop that arrives meanwhile waits for it. The event before an edit plans nothing on its own thread: the content the file held and the proposed content are planned on background threads. A file that was only read is planned on a background thread too, and so is a file with findings still to tell that an event finds changed on disk. No event holds the session lock while a file is planned or while git is read for what a file's commit holds. An edit whose file cannot be taken in on the event's thread, because its checkout's wiring or what the file held before cannot be read or its planning fails, is answered all the same: the file is the session's, the worker's log holds what failed, and a background thread takes the file in again as the event's thread would have, reading what it holds and what it held before and asking for the sync it needs. If that fails too, the log holds it, and what it held before stays unknown when it was not read. Taking a file in reads no wiring: the file is the session's with what it holds now, and is measured against what it held before once that is read, whether or not its checkout's wiring can be read. The wiring is read when its analyses are planned, and a file that could not be planned is planned on a background thread once it can be. An event at whose start a checkout's wiring cannot be read is answered too, with a line in the log, and leaves the check for a sync that replaced the wiring to the session's next event. So does a file whose sync could not be asked for when a background thread planned it: its next planning asks. Until that content is read and planned, a reply tells nothing about the file and counts it as pending under `plan`. Background threads replan the session's other files in the same checkout, four files of a session at a time, and for each of them only the analyzers that say their plan of it can differ once the edited file is written ([`Analyzer.reads`](../analyzer-api/README.md)): a file no analyzer says so of is not planned again, and the others keep the analyses they have. A file that is not planned yet, or was planned with another wiring, is planned by every analyzer. So an edit does not pick up, for the session's other files, a change that is not the session's, such as a class directory a build made again or a config another program wrote: that is seen when the file itself is next planned or at the stop. With N files edited one after another, an analyzer whose plans read none of the others plans 2N times by the last edit, each file as it was and as it is, and 4N by the end of the stop. N files of one detekt task with type resolution read one another, so that analyzer plans N² + N times by the last edit and 2N more at the stop, as every analyzer did before. Files in other checkouts keep their existing plans. Scans of unrelated checkouts process their results on their own threads. Events release the session lock before waiting for scans, analysis, syncs or Gradle advice, so another agent's files do not delay an event. If analysis has not been planned by the reply deadline, it counts as pending under `plan` in the event log. A stop plans every file of the session again.

A shell command affects these checkouts:

1. Checkouts named by path in the command.
2. Checkouts reached by each `cd` the worker can resolve, or the command's starting checkout when it has no `cd`.

A command that names a path in another checkout still writes where it runs, so its starting checkout is scanned after it and counts as one its session's command ran in.

A directory change that only the shell can resolve does not identify a checkout. When a session first has to do with a checkout, the worker reads off the event's thread which source files differ from the checkout's commit and when each was modified: those are not the session's doing, and what each held then is kept as what a later change by the session's shell command is measured against. The session's shell command in that checkout is kept from starting until that is read. `TreeState` then tracks a file that differs from the commit unless it differed then and still has the modification time it had, so a command that keeps a file's time, as `mv`, `cp -p`, `rsync -a` or an archive can, is still seen to have changed the checkout. A file modified after the session entered the checkout is tracked whatever was read, with no modification-time margin. If git could not report on the checkout then, or listed only some of its untracked files, a file that was not read is tracked only when it was modified after the session entered the checkout. It also tracks files changed by commits made in that checkout since the session entered it. The reflog distinguishes those commits from checkouts, pulls, rebases and resets. A scan processes at most 40 files and advances past a commit only after processing all its files. A scan after a shell command leaves the rest to the next scan. A stop scans again until a scan leaves nothing, within its wait, and names the checkout as not read otherwise.

At a Claude Code stop, the worker scans again only if a tool call other than an edit or read occurred after the last scan started, or if that scan failed or left files for later. A scan after a shell command counts toward this requirement. Codex stops always scan because its hooks report only shell commands and patches. `Setup.tellsEveryCall` controls this distinction.

A stop works in steps that share one deadline, `ENTANGLER_STOP_WAIT_MS` after it starts:

1. Scan the session's checkouts that need a scan, all at once. Each scan's own thread reads the checkout's wiring, if the scan found a changed file there or the session has changed a file there, and processes the result.
2. Read the wiring of each checkout the session has changed a file in. A wiring already in memory is used as it is; one whose build logic changed is read off the event's thread. Each build that one of the session's files is not synced with as its checkout is now is then asked to sync, once for a module and its reasons, whoever changed the build: an edit of the session's own asks at once, and a build script another program wrote is found here.
3. Plan every file of the session again, the files that held findings first. Planning runs four files of a session at a time, because a plan reads the disk, can start five analyses and can close compiler sessions. Across sessions it runs four files for each of the `ENTANGLER_AGENT_SESSIONS` agent sessions that may hold compiler state, 32 by default, so a session's planning waits for another session's only when more sessions than that plan four files each.
4. Wait for syncs, then for analyses.
5. Read every file of the session once more. A file that holds something else than step 3 read, written while the stop waited, is taken in as it is now: nothing found in what it held before is told or counted, its analyses are waited for as far as the stop's wait still reaches, and the files are read again after that wait. A file written that late whose analyses cannot be waited for is listed as unfinished. The stop so answers for what each file holds when it answers, as a reply during a turn does for a file it tells a finding of.

When a sync that files of a session wait on ends, the worker plans the session's files in that checkout again at once, off the events' threads and without waiting for the session's next event. A stop that comes right after a sync then finds what planning reads of the new build already read. Before, such a stop planned every file against the new build inside its wait: 5 to 9 s for 29 to 53 files in the event log, where a stop's planning otherwise takes 1 ms a file at the median.

Planning during a stop reads each fact that plans share once: the one-second reuse of file attributes, classpaths, git status and source-set listings lasts for the whole stop, so a session's files in one module cost one read of the module and not one a second. A fact the worker is told has changed is read again.

A stop does not pass with something unknown. It is held once, with one line for each of these that applies, after the line for findings or a sync:

- A checkout git could not report on, with no merge, rebase, cherry-pick or revert unfinished in it, is listed once, with the `check` command for the files the agent names: which files a shell command changed in it is not known. It is listed again only after a look that git answered.
- When git did not tell the commit a checkout was at as the session came to it, the next look reads that commit from git's record of where `HEAD` has been and when it moved, and goes on as if git had told it then. The record does not tell when it does not reach back to a move more than a second before the session came, when `HEAD` moved within a second of then, or when its moves are not in the order of their times. The look then starts from the commit the checkout is at, and the checkout is listed once as one git could not report on: what was committed in it before that look is not known to be the session's. Later looks are told everything.
- A look that fails, or whose findings cannot be taken in, counts as one git could not report on, and the worker's log holds what failed. A look whose own thread cannot read the checkout's wiring logs that and is taken in all the same. The checkout is looked at again at the next stop or shell command, which finds the same files changed.
- A checkout whose scan or wiring was not read by the deadline is listed with the `check` command for it. The session's files in a checkout whose wiring was not read are left as they are until its next event.
- A file whose planning or analyses are not finished is listed with the `check` command that waits for it, once for the content it has and the analyses that are unfinished. A later stop that finds the same analyses of the same content still unfinished does not wait for them and does not list the file: the stop passes, and its entry in the event log counts the file under `unfinished`. What its analyses find reaches the agent at its next event. Analyses planned anew since the file was listed, as after another file of the session or an analyzer's rules changed, are not the ones that stop found: a later stop waits for them and lists the file again if they are unfinished. A later stop waits for the file's planning too, unless the planning the earlier stop found unfinished is still under way: then it passes the file. Once that planning has ended, the analyses it started are not ones the earlier stop found, so a later stop waits for them and lists the file once more if they are unfinished. A file that waits on a sync is covered by the sync's line.
- A file that type resolution answered for as its build was synced, while that build is out of date now and no sync of it is under way, is listed once as not analyzed, with what the build says: when the sync failed, what Gradle said and when it is tried again, or the reason a sync that went through left as it is. No reply tells what type resolution said of such a file, during a turn or at its end.
- Findings that cannot be placed before or after the session, as [Findings](#findings) says, are listed once each, whether or not the stop is also held for findings.

A stop the harness says was already held once (`stop_hook_active`) cannot be held again, and is looked at all the same: it scans, plans and waits as any stop does, and its entry in the event log holds the same counts. What it finds goes to the next reply the session's own agent reads, at a prompt or a tool call:

- Findings are told there as at any reply. The stop counts none of them as told.
- A file an analyzer could not say anything about, a file that holds unplaced findings, a file whose analyses are still unfinished then, a checkout that is still not read then, and a checkout git still cannot report on each get the line a hold would have given them. A file whose analyses ended in between gets no line, and what they found is told.
- A file an earlier stop already listed as unfinished, for the same analyses, is passed as at any later stop.
- A subagent's stop that was already held once leaves the same to the session's own agent, which answers for the subagent's files from then on.

The entry of such a stop lists under `carried` the kinds of line it would have been held with. If the session sends no further event, the agent is not told.

Once a file that held findings is planned again and still holds one, the stop is held at once: it does not wait for other planning, syncs or analyses, and lists the files that are not finished. If such a file was written meanwhile and no file holds a finding once the files are read again, the stop waits for the planning, syncs and analyses it skipped, as a stop that was not held at once does.

With `ENTANGLER_STOP_WAIT_MS` at 0, a stop that needs a scan is always held this way, and one with a file to plan is held once for that file's planning and once more for the analyses it started, for the content the file has. It is never held a third time while the file holds the same and its analyses are the same ones, however many times its stops plan it again.

Three kinds of unfinished file pass a later stop, each having been listed once with the `check` command that waits for it: one whose same analyses are still running, one whose planning is still the planning the earlier stop found under way, and one the worker is [planning again by itself](#a-build-rewriting-a-files-classes) after a build rewrote its classes. What their analyses find reaches the agent with its next reply, or holds the next stop that finds them finished.

The stop's entry in the event log counts the checkouts that were not read or that git could not report on as `unread`, the files whose planning had started as `replanned`, the files it passed unfinished as `unfinished`, and each unfinished analysis or planning as `pending`.

An event whose entry cannot be written to the event log is answered as it would have been, and the worker's log holds what failed. So does a file's planning off the events' threads that breaks off: the file stays unplanned until the next stop plans it again.

Every entry says what its reply was:

| Field | Values |
|---|---|
| `heard` | False when the agent does not read the reply: the event waited more than four seconds to be handled, or the harness shows its agent nothing before a tool call. Nothing is gathered or held for such an event, and what its reply would have told once is told with a later reply |
| `unsent` | True when the reply was ready only after the harness had stopped waiting for the hook, going by the seconds its hooks wait at that moment, counted from when the worker received the event. The findings such a reply carried are not counted as told: they go out with the next reply, and the entry's `told` is empty. Nor does anything else it said once count as said: what it told once of a file, of the build or of the session is told again, and a stop it held is held again for the same |
| `held` | At a stop, whether the harness said the stop had already been held once. Such a stop is looked at and not held |
| `carried` | At such a stop, the lines a hold would have had, which are left to the next reply: `findings`, `sync`, `unanalyzed`, `unplaced`, `unfinished`, `unread`, `unanswered`, `lost` |
| `shown` | The findings a hold listed, whether an earlier reply told them or not: file, analyzer, rule and line. `told` holds only those among them that no reply told before |
| `hold` | The lines of a hold, in order: `findings`, `sync`, `rebuilding`, `outrun`, `silent`, `unanalyzed`, `unplaced`, `unfinished`, `unread`, `unanswered`, `lost`. Of files the worker gave up planning again, `rebuilding` is for those a build was rewriting the classes of, `outrun` for those whose every run had a file it is read beside written before it, and `silent` for those whose analyzer git gave no answer. `unanswered` is for a checkout git could not report on, and `lost` for one where git could not tell which commit it was at when the session came to it |
| `notices` | The messages of any other reply, in order: `standing`, `tasks`, then what a stop that could not be held left to it (`rebuilding`, `outrun`, `silent`, `unanalyzed`, `unplaced`, `unfinished`, `unread`, `unanswered`, `lost`), then `unconfigured`, `sync`, `unbuilt`, `rebuilding`, `outrun`, `silent`, `unchecked`, `findings` |

### Subagents

Claude Code sends a subagent's tool calls with the session's id and an `agent_id`. The actor key is the session plus subagent id, or the session alone. What is told once is told once to each actor: what a build Gradle cannot configure said, that files wait on a sync, the rules an analyzer cannot check, and the findings a Gradle command's review listed. A subagent's reply is not one the session's own agent reads, so each is told for its own files, and what a subagent was told is forgotten when it stops. A reply that is not read puts back what its own actor was told once by that reply and nothing else: events can overlap, those of two actors and those of one actor's parallel tool calls, and what another event told meanwhile stays told, also of a file an actor took from the other during the event. An event notes what its actor was told once so far only when it has waited for all it waits for, and handles no other event of the session from then until its reply is decided. The one thing a stop sets before it waits, the syncs its actor's stops have waited for, is put back only while no later stop has replaced it.

- A file belongs to the actor that last edited it. A checkout scan assigns a changed file to the subagent with the most recently started shell command, provided that subagent is still running and no scan has been processed for that checkout since the command ended. A command claims the checkouts it names and the session's other checkouts that no other subagent's command has claimed. Without a qualifying subagent, new files belong to the session's own agent and existing files keep their owners.
- A file an agent edits is taken in at the edit with the time it was last modified, so a scan finds it changed only once it is modified again: a subagent's command that leaves the file alone does not take it from the agent that edited it. A scan also reads the session's files it does not list, and those it lists with a time no later than the one they were taken in at since it began, and takes in one whose content differs from what it was taken in with, which covers a file rewritten within the same tick of the file system's clock. A file the session gave back, holding again what it held before the session changed it, is no longer one it took in at a time: a scan finds it changed as it finds a file the session never changed, whatever time a command leaves it with.
- The worker reports findings to the file's owner on that actor's later tool calls.
- The worker holds a subagent's stop once for its own files. It considers the subagent stopped when it allows the stop, or when the session's stop lists background tasks without that subagent among the running tasks.
- Files owned by a running subagent do not hold the session's stop.
- A file a scan finds changed while subagents run, with no subagent's command to assign it to, is the session's own agent's only if a shell command of that agent was running when the file was last modified. Otherwise it is some running subagent's: it does not hold the session's stop, the only running subagent answers for it at its stop, and the session's own agent inherits it once no subagent runs.
- When a subagent stops, the session's own agent inherits its files. The worker clears the record of findings reported to the subagent. It reports remaining findings at the session agent's next tool call or holds its stop.

Codex's hooks carry no subagent id, so every file is the session's.

When shell commands ran and when a session entered a checkout are compared with when files were modified, so the worker reads those times from the clock the file system stamps files with: once for each hook event, and once when a session enters a checkout, it writes the one-byte file `stamp` in its runtime directory and takes that file's modification time. Linux stamps files from a clock that runs up to a tick behind the system clock, so a file a command wrote as it started would otherwise be stamped before the command.

### Sessions in one checkout

A checkout scan detects changes but cannot identify who made them. The worker records the interval between each command's before and after events for each session and checkout. It assigns files to sessions by modification time:

| The file was last modified | It belongs to |
|---|---|
| While only one session's shell command ran in the checkout | That session, whichever session's scan finds it |
| While several sessions' commands ran | No session: it cannot be told whose change it is |
| While no session's command ran | The session a scan gave it to last, if that session sent an event in the last five minutes. Otherwise the session whose scan finds it, if no other session has run a command in the checkout and sent an event in the last five minutes, and else no session |

- Direct edits take priority over scan assignments. The file belongs to the editing session as long as that session has sent an event in the last five minutes.
- The worker stops reporting a file to a session after another session takes ownership.
- A file that belongs to no session is taken in by each session that may have changed it: those whose commands ran when it changed, or with none running those that work in the checkout and whose scan finds it. Everything the analyzers find in it is unplaced for each of them, whatever it held before: no reply tells it as introduced, and the first stop of each session is held once to list it, saying that the file changed in a checkout the session shares and that it cannot be told which session changed it. The entry's `hold` names the line `unplaced`. The file stays so for the session, also after a later change that is the session's own.
- A command with no reported end counts as running until the session's next prompt or the end of its turn.
- The latest 64 spans per session and checkout are stored separately; earlier spans are combined into one.

### Findings

- Edits and stops replan baseline and current analyses because rules or build outputs may have changed. The worker retains a snapshot if it still matches.
- A finding is introduced when the baseline does not account for its analyzer, rule, message and trimmed source line. Repeated identical findings are counted separately.
- A reply after a tool call includes up to 15 findings and ends with `and N more` when needed. Only shown findings count as reported; the rest appear in later replies. A reply that is ready only after its hook's time limit shows nothing, so its findings are not reported either and go out again.
- The worker withholds an analyzer's findings if its baseline is unreliable. A stop then holds once for the file as unanalyzed: its message says that what the file held before the session changed it could not be analyzed, so which of its findings are the session's is not known, and gives the `check` command that prints them all. A file such an analyzer finds nothing in holds no stop. A degraded analysis reports only compiler errors that type-resolution detekt can confirm for a new file or a file compiled before the change. A failed Spotless check withholds all findings for the file.
- One analyzer's findings are withheld for another's result in two cases, which the analyzers declare as what their findings rest on. Every analyzer but Spotless rests on the content being source, which a `FAILED` Spotless run denies. Lint rests on the content compiling, because lint reports no compiler errors and reads a name it cannot resolve as unresolved; only type-resolution detekt says whether the content compiles.
- Lint's findings in a file type-resolution detekt could not compile are told when compiler errors are all that went wrong: its result is `DEGRADED`, its run was not unsettled, and it names no classes that are [behind their sources](../analyzer-detekt/README.md#classes-behind-their-sources). Lint's run then read the same file against the same classes as a build's lint task would, but for the names in those errors. Those findings are told and hold a stop like any other, and the message ends with a line per file: `<file> has compiler errors here (<what type-resolution detekt said>), and lint read the names in them as unresolved. What lint found in it is what it finds in the file as it is. A check that needs one of those names may find something else once the file compiles.` What lint would find with those names resolved stays unknown, and the `DEGRADED` result is reported as before. Advice about a Gradle lint task still treats such a file as one lint could not check.
- Lint's findings stay withheld, and are counted as `withheld` in the event log, when type-resolution detekt failed, did not run, was unsettled, or compiled the file against classes behind their sources: lint read those classes too, and resolved names against declarations the sources no longer have.
- Once a session changes more than one file in a checkout, type-resolution detekt and lint read each file's earlier content beside the session's other changes as they are now, not beside what those files held before the session. A finding counts as introduced only when that earlier content does not have it: the change to the file brought it in. A finding the earlier content has too was there before the session or comes from its change to another file, and when the earlier content cannot be analyzed beside the other changes none of the file's findings from these analyzers can be told apart. Such findings are unplaced: no reply tells them as introduced and no stop is held for them as the session's. A stop is held once to list them, up to 15 and the count of the rest with the `check` command, and says that it cannot tell whether they were there before. A finding listed so is not listed again while the file stays the agent's, and one that appears later is. A file changed in another checkout does not count: it is not what this checkout's files compile against.
- Telling an unplaced finding apart takes the file's earlier content analyzed beside the other files' earlier content, which an analyzer cannot be given: it reads the other files from the checkout. The comparison above costs no analysis that was not already planned.
- Every finding of a verdict that says the build's task reports the whole of the file counts as introduced, including baseline findings. Spotless says so of a file that differs from the commit [a format ratchets from](../analyzer-spotless/README.md#a-ratchet).
- Type-resolution detekt uses the same language and API versions, compiler arguments, opt-ins, explicit API mode and compiler plugins as the file's Kotlin compile task, as reported by the [sync](../sync/README.md#what-the-model-holds). It suppresses compiler errors that could result from a plugin [detekt's tool half could not load](../analyzer-detekt/README.md#compiler-plugins). These errors do not cause the worker to withhold detekt or lint findings.
- If the build may still need to generate code for the file's module, the worker suppresses all compiler errors for files with unresolved references. Missing generated code can cause secondary errors on other lines. It reports every error for files with no unresolved references.
- If a Kotlin file compiles for the usual variant but references a package available only on that variant's classpath, the worker also compiles it for each other variant whose Kotlin compile task has the file among its sources. It reports errors as `kotlin` findings with the variant name: `does not compile for release: Unresolved reference 'tooling'.` The other variant's classpath is the one a [sync](../sync/README.md#what-the-model-holds) read from that task, and never one made from the usual variant's. A variant is compiled for only when every file of its classpath is there, every source set on it is built here, its own classes among them, and each of those source sets is built from the sources as they are: its classes are newer than every file they are made from, whatever the branch has changed. What classes are made from is the directories a sync read from the task that compiles them, the directory that holds each of those, which is where a source set keeps its resources and what code is generated from. A build script is not among them: what it changes of a classpath is read by a sync, so a variant is still checked after a script gains a dependency, and code a changed script would have the build generate is not seen until the variant is built again. The worker walks those directories by modification time on each check that reaches the comparison, because git's list of changed files leaves out a file that a checkout wrote again. Classes cannot be compared when the sync read no sources of the task that compiles them, when the files the classpath has for them do not name one such task, when they stand in from another build, or when nothing says when they were compiled, and the variant is then not checked. Otherwise the file's result says so, as `not checked for release: the release classes of app are not built here (:app:compileReleaseKotlin builds them)`, and an agent is told once in a session for the module, as for rules lint cannot check. A file whose compile task the sync read no classpath of is not checked for the variants the sync told apart, and says so.
- While a changed Kotlin file waits for a sync, the worker marks its type-resolution detekt results as pending. It tells the agent once that Gradle is loading the build configuration, how long the sync has been running, how long the previous sync took, and the `check` command to wait for it. After the sync, the worker analyzes the file again and reports findings with the next reply. A stop waits up to `ENTANGLER_STOP_WAIT_MS` for the sync, unless the build's last sync in this worker took longer than the time the sync has run plus the time the stop has left. If the sync takes longer or is not waited for, the worker holds the stop once with the same message. Later stops in the session do not wait for that sync again.
- A held stop says how many files have findings from the session and lists the findings under their files, up to 15 of them by the path of the file and then by line, whether an earlier reply told them or not. A file is named from the session's directory, or by its whole path outside it. When there are more, the last line says how many and gives the `check` command that prints them among every finding it has for those files: it takes the files, or for more than five files their checkouts. Only the listed findings count as reported, and the rest go out with later replies. The harness's `stop_hook_active` limits the hold to once. If findings disappear by a later stop, the worker forgets them and can report them again if they return.
- If no findings or syncs remain, the worker holds the stop once for each unchanged file with a `SKIPPED`, `DEGRADED` or `FAILED` analyzer result: an analyzer that covers a file and did not run leaves what it would find as unknown as one that failed. Once means once for the content the file has: a result that is run again at each stop, as a `FAILED` one is, does not hold a later stop while the content is the same. There is one message for each reason and checkout: it lists up to five files, the failure reason their first analyzer gave and the Gradle tasks that run those analyzers. For a `SKIPPED` result the message says that static analysis did not run on the files, and names the Gradle tasks the analyzers gave as building what they lack. If a build was rewriting the classes a file compiles against, the worker first [plans the file again by itself](#a-build-rewriting-a-files-classes). While it does, a stop names the file once as unfinished. Only when that is given up does the message give the file its own line asking the agent to run `check` after the build ends, at a stop, or with the next reply when a stop already named the file. This unsettled result is `FAILED`, so the worker discards it and analyzes the file again on the next request. The event log counts these files as `unanalyzed` in the stop entry.
- A stop ignores files deleted before the reply is decided, including files a command deletes while the stop waits for analysis.
- A file that again holds what it held before the session first changed it is no longer the session's. A stop plans nothing for it, says nothing of it, and counts the findings the agent was told of in it as resolved. The session answers for the file again once it changes it.
- The worker does not hold a stop for a `SKIPPED`, `DEGRADED` or `FAILED` file while a git command locks the checkout's index, as checkout, reset, merge and stash do while rewriting the working tree. It checks `index.lock` in the checkout's git directory; for a linked worktree, the `.git` file identifies that directory. The event log still counts the file as `unanalyzed`. The session retains ownership, and its first event after the lock disappears rereads and replans its files in that checkout. This exemption applies once per unchanged file, so a lock left by a dead command holds the next stop.
- If type-resolution detekt cannot compile a file because it references declarations from a source set that no worktree has built, the worker reports the missing outputs with the edit reply or the first reply after analysis finishes. The message lists the files, source sets, such as `the debug test fixtures of <module>`, and each source set's compile task from the sync. It reports this once per file and missing dependency, and again if either changes. An unchanged file with this report does not hold the stop as unanalyzed.
- If an analyzer's result says it cannot check some rules in a module, as [lint says](../analyzer-lint/README.md#tool-half) of checks that list the module's files and of checks that ask for a lint model it does not have, the worker tells the agent once in a session for that analyzer, module and set of rules. The message names the rules, gives the analyzer's own note of why, which can be one reason for some rules and another for others, names the Gradle task that reports them, and says that findings from those rules do not come from entangler while that is so. It goes out with the first reply the agent reads before a tool call, after one or at a prompt, never at a stop. It holds no stop and does not count the file as unanalyzed. Other files of the module do not repeat it, and a session that went idle is not told again. The event's log entry lists the rules in `unchecked`. `bin/entangle check` shows the analyzer's note on each line instead.
- The same message reports a source set whose classes are [behind a source file](../analyzer-detekt/README.md#classes-behind-their-sources) that declares a name the compiler could not resolve even with that file supplied as source. It names that file and the name: `classes that are behind their sources: the debug test fixtures of <module> (<file>, which declares <name>)`. The worker reports none of the file's compiler errors until those classes are compiled again.
- Claude Code gets the line as `hookSpecificOutput.additionalContext`, which continues the turn without showing the person an error. Codex gets it as the `reason` of `decision: block`. Antigravity gets it as the `reason` of `decision: continue`. pi's extension gets it as the `reason` of `decision: block` and continues the run on it, and OpenCode's plugin continues the session on it the same way.
- If a harness does not deliver messages to the agent before tool calls (`Harness.hearsBeforeTools` is false), the worker gathers no findings and gives no Gradle advice before the call. It delivers that information in the reply after the call.

`Wording` renders replies. `Record` logs the handling of each event. For analysis failures, it retains only the first 300 characters of the note's first line.

### Memory

| What a session holds | Kept after its last event |
|---|---|
| Which files it changed, reported findings, the checkouts it works in | 12 hours, then the session is forgotten |
| Each changed file's content before the session first changed it | 12 hours, with the session |
| Current content, analyses and wiring | `ENTANGLER_AGENT_IDLE_MINUTES`, 20 by default |
| Compiler sessions used by its analyses, and lint's cached trees for those sessions | The same interval, unless another active session uses them |

The next event after the idle interval rereads changed files against what each held before the session first changed it, and retains the record of reported findings, so what a file held uncommitted before the session is not the session's after a rest either. Git is not asked again, so a checkout git cannot read then keeps its files.

At most `ENTANGLER_AGENT_SESSIONS` agent sessions hold compiler state, 8 by default. When the limit is exceeded, the worker releases the compiler state held by the session with the oldest last request. Compiler sessions shared by another holder remain open. A live agent session holds 0.2 to 0.3 GB of compiler state, up to about 2.4 GB for eight sessions in the default 4 GB heap. `check` and benchmark analyses have no agent holder. Per-analyzer capacity and idle limits also apply; see [settings](../bin/README.md#settings).

`status` reports held compiler sessions, cached results, resting agent sessions and releases caused by idle time or capacity.

### What agents are told of check

Session-start advice and advice about Gradle commands that repeat analyzer work use `check <file or directory>...`. Both end with the same two sentences to direct agents to use `check` after edits and for their final verification:

```text
A directory stands for the files under it that the branch changes and an analyzer covers, so check . at the checkout's root checks the whole change. It exits non-zero when something is wrong, and format takes the same arguments.
```

Standing advice includes the launcher's path in the `format` command. Held-stop and sync-wait messages name the files to check without repeating the command's behavior. The exit values are in [bin](../bin/README.md#what-check-and-format-say-and-how-they-exit).

### Gradle tasks

Standing advice tells agents to skip analyzer tasks, including for final verification. When typed detekt replaces its Gradle tasks, the advice notes that it also reports compiler errors in changed Kotlin files. When lint tasks are included, it lists the files lint checks here (Kotlin, a module's own build scripts and its XML resources) and those it does not (Java, Android manifests and resources that are not XML).

Commands always run unchanged. `GradleAdvice` compares the branch with its base on `origin`'s default branch when a command [asks for analyzer tasks](#which-tasks-a-command-asks-for) and every part of the command runs in one checkout.

| Scope | Reasons to withhold advice |
|---|---|
| Whole command | An unfinished merge, rebase, cherry-pick or revert; incomplete git listings; no readable branch base; an unreadable changed source; a build not synced with the checkout's current inputs |
| Individual task | An input change outside the analyzers' coverage, including Spotless targets with file types excluded from shell scans; more than 400 changed source files, or 40 for type-aware analyzers; a requested lint task with `checkDependencies` when the branch changes sources outside that task's project; an analyzer unable to check a file or finish in time |

#### Which tasks a command asks for

`gradleAsked` interprets commands as the shell would, where it can determine the behavior. It recognizes a Gradle invocation when the first word is `gradle`, `gradlew` or a path ending in either name. It supports these forms:

| Form | Example | Taken as |
|---|---|---|
| A direct Gradle invocation, optionally preceded by `time`, `nohup`, `exec`, `command`, `caffeinate`, `timeout <time>` or command-local variable assignments | `GRADLE_OPTS=-Xmx2g timeout 600 ./gradlew detekt` | `detekt` |
| Redirection, pipes, background execution, subshells, groups, line continuations with `\`, and keywords `if`, `then`, `else`, `elif`, `while`, `until`, `do`, `!` before the command | `(./gradlew lint > lint.log 2>&1 &)` | `lint` |
| A variable assigned a literal value, optionally using `export` or `+=`, and referenced as `$G` or `${G}`. Unquoted values split at spaces | `G="./gradlew --offline"; $G :app:detekt` | `detekt` |
| A variable in a task's name | `P=:orders:party-size; ./gradlew $P:detekt` | `:orders:party-size:detekt` |
| A `for` loop over at most 64 literal words or values from such a variable, terminated by `done` | `for t in spotlessCheck detekt; do $G $P:$t; done` | Both tasks |
| A script written with `cat > file <<'EOF'` and then run through `bash`, `sh`, `zsh`, `dash` or `ksh`, or invoked directly by path | `cat > final.sh <<'EOF'` ... `EOF`, then `bash final.sh` | The script's tasks |
| A here-document passed to one of these shells as a script | `bash <<'EOF'` ... `EOF` | The script's tasks |
| An existing script file of at most 65,536 bytes, inside or outside the checkout. If invoked directly by path, it must end in `.sh`, `.bash` or `.zsh`, or name one of these shells on its first line | `bash build/final.sh`, `sh ./x.sh`, `./x.sh` | The script's tasks |
| Command substitution or process substitution | `out=$(./gradlew detekt 2>&1)`, `diff <(./gradlew detekt) expected.txt` | `detekt` |

The worker parses scripts the same way, without inheriting variables from the invoking command. In scripts, it recognizes only Gradle invocations that run unconditionally. It ignores invocations after `then`, `else` or a loop's `do`, inside a `case`, or after `||`. In the command itself, it recognizes those invocations too.

Relative paths resolve from the command's current directory: the session's directory or a directory reached by `cd` with a plain path. Every script requesting a task must run in the command's checkout. The worker interprets its `cd`s [the same way as the command's](#guidance-session).

Advice omits tasks in these forms:

| Not taken | Example |
|---|---|
| A variable not set by the command, set from command output, or assigned inside an `if`, a `case` or an unsupported loop, after a pipe or `||`, in a subshell or in the background | `$G detekt`, `P=$(cat module.txt)`, `[ -x gradlew ] \|\| G=gradle` |
| A positional parameter, a default such as `${TASK:-detekt}`, an array, a pattern or a brace expansion | `./gradlew "$@"`, `./gradlew :app:{detekt,lint}` |
| A loop variable when the loop uses unsupported values, is nested inside an `if`, `case`, `while` or `until`, or has no `done`. Literal task names in these loops are still recognized | `for t in $(cat tasks.txt); do ./gradlew $t; done` |
| Tasks after `-x` or `--exclude-task`, the value of another option, and Gradle invocations using `-p`, `-b` or `-c` | `./gradlew test -x :detekt-rules:test` |
| Gradle named in a quoted string, a comment or a here-document that is not run | `git commit -m "run ./gradlew detekt"` |
| Shell commands passed as strings, `eval`, `source`, aliases, `xargs` and function calls. The parser reads function bodies at their definitions as though they ran there | `bash -c './gradlew detekt'` |
| A script written by another method, appended to, written conditionally, or written through an unquoted here-document containing `$`, a backtick or a backslash. Once a command writes to a filename the parser cannot determine, it stops reading scripts from disk | `echo './gradlew lint' > final.sh; bash final.sh` |
| A script after an unresolvable `cd`, a missing script, a script over the size limit, a script invoked by another script, or the ninth script in one command | `cd "$ROOT" && bash final.sh` |
| `~` and `$HOME` in a script's path | `bash ~/final.sh` |

The worker recognizes no task requests if the command leaves a quote, substitution or here-document open, or expands to more than 5,000 commands after loops. It reads each script file once per event and neither retains nor logs its contents.

Advice remains silent when all findings predate the branch because the Gradle task could still fail. Deleted resource files have no content to analyze. For a requested lint task, the worker checks remaining files with the same name in other directories of the same resource type, such as a wide-screen layout after deletion of its default layout. Every finding in those files counts as introduced by the branch. See [sync](../sync/README.md#which-detekt-task-answers-for-a-file) for the tasks that repeat each analyzer and the detekt task responsible for each file.

### A build rewriting a file's classes

Lint and detekt with type resolution answer `a build was rewriting the classes this file compiles against` when a class directory or the classpath changed under a run, and detekt with type resolution also when a jar its compile task names has gone since the classpath was last read or is not there while a Gradle build runs in the checkout. The worker then plans the file again by itself, and what the new run finds reaches the agent like any later finding: with the next reply it reads, or at a stop.

| Constant | Value | What it bounds |
|---|---|---|
| `SETTLE` | 2 seconds | How long the class directory the run saw changed, or the entry it saw gone, must be there and hold the same files before the file is planned again. One timer looks at every waiting file each period. A run that named neither waits one period |
| `RETRIES` | 3 | How many times a file is planned again for the content it has. Runs took 7 seconds at the median and up to 57 where builds compiled a source set every one to five minutes |
| `RETRY_LIMIT` | 5 minutes | How long after the first unsettled run the worker keeps trying, so a build that never goes quiet ends with the answer above |

- A file whose content changes is dropped from the wait: the new content has analyses of its own. An unsettled run of content the file no longer holds starts no wait. So is a file of a session that rests, and one whose build is not synced as the checkout is, which the [sync](../sync/README.md#when-a-sync-runs) answers for.
- A file the look at which fails is dropped from the wait too, and the worker's log holds what failed: its session's next event or stop plans it. The other files are looked at again a period later.
- A run that finds mid-way that the file's build is to be synced again says so, as planning the file anew would, and not that a build was rewriting its classes.
- A stop does not wait for a retry. It names a waiting file once as unfinished. A file is held once for the content it has: when the retries are given up after a stop named it, no later stop is held for it, and the agent is told with the next reply it reads that a build was rewriting its classes. A file no stop had named holds the next stop with that message.
- The event log's entry for an analysis that followed retries says how many in `retries`.

### A file written between a plan and its run

Detekt with type resolution plans a file from what the [other files of its detekt task](../analyzer-detekt/README.md#planning) and the other files it is read beside hold, and its run reads them. Lint does the same with the module's files that a Kotlin file names. When one of them was written in between, the run does nothing and says it was outrun. `Scheduler` then plans the file again at once and answers the request with the run of that plan, so the agent and `check` get what the files hold now and no word of the first run. The result is kept under the new plan's fingerprint and nothing is kept under the first's.

- A request plans a file again at most three times (`REPLANS`). When the last run is outrun too, the answer is `FAILED` and unsettled, with the note `<file>, which the file's detekt task reads with it, was written while the file waited to be analyzed`, or `<file>, which the file is read beside, ...` for a file outside the task. The file is then planned again [as one a build unsettled](#a-build-rewriting-a-files-classes), one period after the run, each time with up to three plans more.
- Once those retries are given up, the agent is told that source files the file is analyzed beside were written each time the analyzers were about to run, in place of the message about a build, and `check` ends with `wait until the files it names are no longer being written`.
- The stat `plans outrun|<analyzer>` counts each plan made again.

### A git that gave a plan no answer

Spotless asks git what a [ratchet](../analyzer-spotless/README.md#a-ratchet) compares a file with, and buf asks it for the files of a module. A git that could not be started, had not ended in ten seconds or failed has answered neither question, so the plan is a run that does nothing: `FAILED`, unsettled and unanswered, with a note that names what became of the command. Nothing is kept of it.

- The file is planned again [as one a build unsettled](#a-build-rewriting-a-files-classes), one period after the run. It is not planned again at once: a git that did not end in time has already cost the request its ten seconds.
- Once those retries are given up, the agent is told that git gave no answer each time the analyzers asked it what to check the file against, in place of the message about a build, and `check` ends with `see that git answers in the checkout`.

### What an analyzer says when it cannot answer

An analyzer that covers a file and returns a result other than `OK` includes a note for `check` to print. When the worker knows the next step, the note describes it and identifies the tasks or sync that `check` [repeats in its last line](../bin/README.md#what-check-and-format-say-and-how-they-exit). A stop reports each such result to the agent [once for what the file holds](#findings).

| Note | Analyzer | Next step |
|---|---|---|
| `no worktree has built a lint model that covers <module>/<source set> (<task> writes it)`. For a test source set of a kind no lint model is written for, such as a test suite's: `... covers <module>/src/main, which <module>/<source set> is analyzed with as no lint model is written for it (<task> writes it)`, or `no lint model is written for <module>/<source set>, and the sync found no compile classpath named for it to analyze it with the model of <module>/src/main` | detekt with type resolution, lint | Run the model-writing task reported by the sync for the source set: `generate<Variant>LintModel`, with `UnitTest`, `AndroidTest` or `TestFixtures` before `LintModel`, using Android Gradle plugin 9.5.1 task names. For other test source sets or syncs that predate model-writer reporting: `(the sync named no task that writes one)` |
| `no worktree has built a lint model for <module> (<task> writes it)` | lint, for a script or a resource | Run the corresponding task for main sources |
| `no worktree has built <jar> (<task> builds it)` | detekt and Spotless for a jar of rules, lint for a jar of checks | Run the task reported by the sync for the jar, or `(the sync named no task that builds it)` |
| `not built here: <source sets> (<task> builds them).` | detekt with type resolution | Run the compile tasks |
| `not analyzed yet: <source set> are behind <file>, which declares <name> (<task> compiles them). Read as source, <file> did not give the compiler <name>[: the compiler knows a package from the classes it has of it, and has none of <package>][, and has a compiler error of its own at <line>:<column>: <message>]. Check again once they are compiled.` Or, in place of the second sentence, `<file> was not among the <count> files read as source.` | detekt with type resolution | Run the task the note names, then check the file again. Where the classpath says which jars and class directories it has of the classes, the note has `, in <jar or class directory> (<task> writes it)` in place of `(<task> compiles them)`: each jar, and each class directory the Kotlin compile task writes, that is no newer than the file, or all of them when each is newer, with `(no sync read which task writes it)` for one whose task no sync read. Without a task from the sync, the note names none |
| `not analyzed yet: the <variant> resource class of <module> is behind <file>, which declares <name> (<task> generates it). Check again once it is generated.` | detekt with type resolution | Run the task, then check the file again. See [resource classes behind their resources](../analyzer-detekt/README.md#resource-classes-behind-their-resources) |
| `N compiler errors, first at ...` | detekt with type resolution | Fix the errors; `check` prints them in full |
| `a build script changed since the build was synced, and the sync of it failed at <time> (<first line of what Gradle said>) and is tried again at <time>, or sooner when a build script changes: what <module>/<source set> compiles against is known once a sync goes through`. After four failures in a row, and whenever the worker is not set to try the sync again by itself: `... is tried again for a file of the build changed or checked after <time> ...` | detekt with type resolution, lint | Wait for the [retry](../sync/README.md#after-a-sync-that-failed), fix what Gradle said, or run a sync |
| `a build script changed since the build was synced ...`, `... is gone ...: sync again`, `the build was synced before a sync reported ... jars: sync again`, `which Groovy the build runs on is not known until the build is synced again`, `...: run bin/entangle sync` | All | Run a sync |
| `a build was rewriting the classes this file compiles against: check again once the build has ended` | detekt with type resolution, lint | Wait for the build to end. The event log's entry for the analysis says in `against` what was seen: `<class directory> changed`, `<entry> is gone`, `<jar> is gone, which was there when what the file compiles against was last read`, `<jar> is not there, and a Gradle build is running in the checkout`, `the classpath was read again and is another` or `the file has no classpath now: ...`, with the first line of a failure when the run failed |
| `<file>, which the file's detekt task reads with it, was written while the file waited to be analyzed`, `<file>, which the file is read beside, was written while the file waited to be analyzed` | detekt with type resolution | Check again once the files are no longer being written. The worker [planned the file again](#a-file-written-between-a-plan-and-its-run) four times in all, and each run found another file of the task written since its plan |
| `no worktree has built <modules>, so what the file imports from there is missing: build the module once` | buf | Build the module; the sync identifies no task |
| `Gradle could not resolve <tool>'s jars: ...`, `the last sync could not read ...` | detekt, lint, Spotless, buf | No known next step; the note includes Gradle's error |
| `<file> is gone, a config of <task>` | detekt | Restore the file |
| `git gave no answer about which Gradle builds the checkout has: check again` | All, and the `classpath` command | Check again: the worker asks git again at the next request. Spotless skips every file of such a checkout, lint the files it reads, detekt Kotlin files and scripts, and buf protobuf files: nothing says which of them a project's analyzer covers |
| `not inside a synced Gradle module`, `<module> does not run Android lint, whose model is where a classpath comes from`, `the files of the root project are not ones lint is run on here`, `Spotless reads the files of its <format> format as <encoding> ...` | detekt with type resolution, lint, Spotless | Run the analyzer's Gradle task; the worker cannot analyze this file |
| `the Spotless tool half is not built` | Spotless | None here: the installation is incomplete |
| What a tool printed when it failed, `plan failed: ...` | All | None |

## Engine: `engine`

### Scheduling and results

`Main` discovers [analyzers](../analyzer-api/README.md) with `ServiceLoader` through each module's `META-INF/services` entry. It gives each analyzer an `AnalyzerHost` that exposes the workspace and no other worker internals. `Scheduler` plans the costliest analyzers first and starts each run on its own virtual thread. Identical requests share a run. The result cache key contains the analyzer's id, planned fingerprint, relative path and content hash, but excludes the worker's build identity. `ResultCache` keeps 4,000 results in memory and retries failed results. A restart clears the cache.

The worker repeats an analyzer's first complete run on a `.kt` file in the background to warm the JIT, without recording the repeats. [Settings](../bin/README.md#settings) control the count. A run exceeding five minutes ends the worker: its limit is a [deadline](#deadlines) set when the run starts and cancelled when it ends. A hung run blocks requests sharing its compiler session until restart.

### Tool halves

`Loaders` isolates each tool classpath behind a parent that exposes only the JDK, the [tool-half contract](../analyzer-api/README.md#the-two-halves-of-an-analyzer) and the analyzer's settings package. A loader discovers the tool half in its jars with `ServiceLoader` and creates an instance on first use for each requesting analyzer. The two detekt analyzers share loaders. Each loader pool keeps the two most recently used classpaths. It closes older loaders and their tool halves once no runs use them. Status and trimming do not create tool halves.

Type-aware runs take turns within a retained compiler session; syntax-only and formatting runs can overlap. Compiler-session limits are in [bin](../bin/README.md#settings). The [lint](../analyzer-lint/README.md), [detekt](../analyzer-detekt/README.md), [Spotless](../analyzer-spotless/README.md) and [buf](../analyzer-buf/README.md) READMEs describe each analyzer's cached data and cache keys.

### Baselines and git

- `BaselineSlices` copies a file's baseline entries from the analyzer's index into a reusable slice. Files with no entries share an empty slice.
- Git status requests whole untracked directories, then the worker lists their files. The worker reads committed content through one `git cat-file --batch` process per batch.
- Every git command has a ten-second limit. On timeout, the worker also ends any processes the command started.
- A command's output goes to a file under `commands` in the runtime directory, which the worker reads when the command ends and then deletes. A process the command leaves running with its output open is not waited for: the worker takes what was written by the command's end.
- Reading a checkout's wiring lists its builds with one git command and lists the build logic of each build that has a stored model with one more. A build with no stored model is unsynced whatever its build logic is, so git is not asked for it until a sync of that build is requested.
- Git returns the same response for an unreadable object and a path absent from the commit. The worker checks those paths in the commit's tree, provided the clone has that tree.

## Workspace: `workspace`

| Part | Responsibility |
|---|---|
| `Worktrees` | Find git checkouts with a root `gradlew`, group linked worktrees and identify files by real path |
| `Wirings`, `Wiring` | Load [synced models](../sync/README.md), select the project's analyzers and [queue syncs](../sync/README.md#when-a-sync-runs): one thread for all checkouts, with at most one running sync and one queued sync per build per checkout |
| The `incremental` package | Run a sync [through the Tooling API](../sync/README.md#through-the-tooling-api) where a build allows it. `Route` decides for each build and says why. `IncrementalRunner` takes the task sync's command, asks through the Tooling API and falls back to the task. `ToolingModels` keeps one connection per build and asks the build's own daemons, or one started with the agent. `SyncAction` runs inside the daemon |
| `Toolchain` | Read version catalogs and find build outputs in this worktree, otherwise the newest copy in another worktree |
| `ModuleModels` | Read a built lint model's source coverage and assemble the compiler classpath |

Detekt with type resolution takes a file's classpath from the Kotlin compile task the sync found for the [detekt task that answers for the file](../sync/README.md#which-detekt-task-answers-for-a-file), and needs no lint model for it. Where the sync found none, the file is skipped with `what <detekt task> resolves types against is not known: <why>`: no compile task stands in for one by its name. `entangle classpath <file>` prints the classpath of the same compile task, with a `stands` line when the answer stands for another task. Where the sync read no compile task's classpath for the file at all, as after a sync with the network, the lint model answers as before. In a module with variants the build runs a detekt task for each: when the first by name compiles against a jar of the checkout that is not built and a later one's classpath is all there, the file is checked as the later one, and the answer begins `checked as <task> does: what <first task> checks it against is not built here: <jar> ...`, with compiler errors too, and names the first task as the one whose check was not run. The same holds for a first task whose compile task is not known. A detekt task whose compile task's classpath the sync did not read takes no other variant's in its place. `ModuleModels` assembles it from the task's `classpaths` entry of the sync:

- Each file the task names that is there, in the task's order. A file outside the checkout that is gone skips the file with `<file> is gone, which <module>/<source set> compiles against: sync again` and asks for a sync. A jar of the checkout that is not there and holds no project's classes, such as a resource class no build has generated, skips the file with `not built here: <jar>, which <module>/<source set> compiles against`, and names the task that generates a resource class, else the file's own compile task, which builds what it compiles against. A jar that was there when the classpath was last read is one a build is rewriting: detekt with type resolution answers `a build was rewriting the classes this file compiles against`, the worker plans the file again once the jar is back, and a jar that stays gone is not built here the next time the file is planned. The answer is the same for a jar that is not there while a Gradle build runs in the checkout, for as long as it runs: the worker reads that from the lock Gradle holds on the checkout's `.gradle/buildOutputCleanup` while a build runs there, which names the process that holds it, and takes a lock in a form it does not know, or one whose process has ended, for no build. The worker's own sync of the checkout holds the same lock, and is no build: while one is running, from when its Gradle begins until the sync has ended, the jar counts as not built here. The worker's own sync of the checkout is such a build. The compile check for another variant leaves such a variant unchecked and names it.
- For a project of the build none of whose named files is there: the replacements below, and without any the source set is listed as unbuilt with its compile task.
- Then the directories the task and the Java compile task beside it compile into, from `outputs`, when a build has written them. Without them the file's own source set is listed as unbuilt.

A class directory is written when it holds a class, or when the compile task that writes it has no source file of its language. A directory that is there with no class in it, while its task has sources, is one a build is compiling into: its source set is listed as unbuilt with the compile task, for the file's own classes, the module's main classes and a project the file compiles against, and no other worktree's classes stand in for it. A sync that named no task or sources for a directory leaves it counted as written when it is there.
- Friends are the task's friend paths. Source directories are the task's, then those of the module's main sources and of its test fixtures when the task compiles against them.

A build synced before a sync read `classpaths`, and a task the sync [could not read](../sync/README.md#what-the-model-holds), use the lint model as lint does. A file of such a task is not checked for another variant, and its result says why the sync could not read the task. Lint always uses the lint model. A classpath read from a lint model is used only while that model is there and the file system shows it to hold what was read: once it is gone, the next request looks for a model again, in this worktree and then the others, and a file with none is skipped with `no worktree has built a lint model that covers ...`. Once a build has written it again, the next request reads it before it answers. The model's four files are compared by device, inode, size, modification time and the time the system last changed them, which no program can set. A model changed in the two seconds before it was read could be changed again with the same times, so it is read again at each request until one reads it later than that. A model written again with what it held keeps the classpath and its compiler session. Which source directories a model covers is kept under the same comparison, and no longer under the modification time of `module.xml` alone.

A lint model represents a build project or its test fixtures as a library jar in Gradle's transform cache. Gradle eventually deletes that jar. If it is missing, `ModuleModels` adds these replacements to the classpath in order:

1. For a project's main classes: the project's build outputs for dependent modules in the checkout that produced the model, falling back to this worktree.
2. For test fixtures: this worktree's compiled class directories for the model's variant, falling back to the most recently built copy in another worktree. It never uses another variant's classes.

A lint model names the test fixtures of a JVM project by the project alone, as `<path>::testFixtures` with no jar, as the Android Gradle plugin 9.5.1 writes it. `ModuleModels` reads that as test fixtures whose jar is gone: their compiled class directories as in 2, else the jar a [sync](../sync/README.md#what-the-model-holds) found the project to offer of its test fixtures, else the source set is listed as unbuilt with its compile task.

The worker compiles fixture Kotlin files alongside the analyzed file if they are newer than the selected classes and differ from the source in the worktree that built those classes. If it finds no compiled output, it lists the source set as unbuilt, with its source directories and compile task. It does the same for the module's own main classes and unit tests when no worktree has built them. The classpath stamp includes the selected outputs, stale files and unbuilt source sets. It also names every file under each class directory on the classpath by its path, the file it is to the file system (device and inode), its size, its modification time and its status change time, listed each time the classpath is read, so a class added, deleted or compiled again gives the classpath a new compiler session. No program can set the status change time, and every write to a file moves it. A jar a build of the repository writes is named the same way: one under the worktree, one the classpath has of a source set's classes, and a resource class. A jar a repository serves is not.

A file may use the internal declarations of the classes of its own source set. For the module's other source sets on the classpath, its main classes and its test fixtures, `ModuleModels` follows the friend paths a [sync](../sync/README.md#what-the-model-holds) read from the Kotlin compile task of the file's source set: the classes are friends when the task names one of them, or a jar the module offers of that source set. Without friend paths for the task, as for instrumented tests or a build synced before they were read, the module's main classes are friends and its test fixtures are not.

A classpath is not used when the module's build script is not the one it was synced with and the lint model was written from another: before the script was written, or in another worktree whose script differs. The file is skipped with `a build script changed since the build was synced` and a sync is asked for, whether or not one is running. The analysis that skips the file asks for it, once for a module within one span of work, so the skip never stands without a sync asked for. A file a session only read and the `classpath` command are the exceptions: reading a file is no reason to run Gradle, so they are told the same and ask for nothing. Syncs run one at a time across all checkouts, in the order asked for. One asked for while another runs or waits is logged with what it begins after: `sync of <checkout> <build> asked for: <reason>; it begins after the sync of <checkout> <build>, which has run for N s and took M s the last time, and after K more asked for before it`. The session is told once that the sync has not started, with the same reason. A sync that is not asked for because one read the same less than its rest ago is logged once: `sync of <checkout> <build> is not asked for before <time>: <reason>, and what a sync reads for it is as it was for the sync asked for at <time>, which failed`. For a file of another module than the one that sync was asked for, the line ends `and the sync asked for at <time> failed with the same build logic, since when no build script of <module> and no settings script of the build was changed`.

The worker uses the same fallback for test-fixture dependencies reported by a sync but absent from the lint model. A source set with no lint model can use its own module's model. Its source directories are those a [sync](../sync/README.md#what-the-model-holds) read from the Kotlin compile task of the set, so a file of another package of the set is found by its package's path under one of them and read as source. A model stored before a sync read them has none: the worker then takes the set's `java` and `kotlin` directories that exist, as the Android Gradle plugin 9.5.1 lays out a test suite, or the set's own directory when it has neither, and a note of compiler errors in a file of the set ends by saying so. It also compiles against its own previously compiled classes, including annotation processor output. If those classes are missing and a sync identified a compile task, the worker lists the source set as unbuilt.

For these source sets, unit tests and test fixtures, the worker marks unbuilt sources as having generated code when a sync found a matching source-generation task. A task in the project's [`generates`](../sync/README.md#what-the-model-holds) list matches if its name differs from the source set's compile task only in the first word. For a source set without its own lint model, the classpath records whether it has generated code even if it has been built.

The classpath also lists the other source sets whose classes it holds, each with its source directories, its Kotlin compile task from the sync and the time its classes were compiled: the module's main sources for its other source sets, its test fixtures, and the main sources and test fixtures of the modules it uses. The time is the newest Kotlin module marker in the class directories, or the newest modification time of the jars that hold the classes. A source set with neither is not listed. The classpath stamp includes this list.

A classpath read from a compile task also says which source sets' classes it cannot compare with their sources. One reason is that the classes are there and nothing says when they were compiled: a class directory with no class file, of a task the sync did not name or read no sources of. The other is that no sync read what a jar's classes are compiled from and no lint model names the module's source directories. Type-resolution detekt then says in the note of a file in order `cannot tell whether the classes of <module> are behind their sources, as ...`, tells an agent once, and does not vouch for compiler errors. A class directory with no class whose task has no source file of its language has nothing to be behind and is not named. A source set whose classes are not there is named as not built, and so is one with a compiler's class directory not there while that compiler's task has a source file of its language, with that task. A classpath read from a lint model says the same of the source sets it has the classes of: for the first reason, classes with no Kotlin module marker that the model route does not date, which are a module's own main classes under its tests, test fixtures in class directories, and a class directory with no class file; for the second, a jar or class directory of a module whose sources neither a sync nor a lint model names. Lint puts those reasons first in the note of a Kotlin file in order and tells an agent once, as detekt does; a build script or a resource file is resolved against no classes and has none. A Java file is never read as source beside a Kotlin one, so a file that names a Java type whose source was written no earlier than the oldest of its classes on the classpath is `not analyzed yet: the classes of <module> are behind <file>, which declares <type>, in <jar or class directory> (<task> writes it)`, whether or not it compiles against the old class. The note names each jar and class directory the classpath has of those classes that is no newer than the file, with the task the sync read to write it: the task that builds a jar the module offers, or the compile task of a class directory. For one whose task no sync read, such as a jar the Android Gradle plugin assembles, it says `(no sync read which task writes it)`. A class directory that holds the type's class files, all written after the Java file was, is not behind it, whatever older classes it has beside them. Nor is a jar that holds the same class files of the type, with the same content, as such a class directory that the sync read the Java compiler of the file's source set to write. Where one of them has class files of the type, the jar of a resource class is not behind the file either: no source is compiled into it. A class directory with none of the type's class files stays behind, since classes of Kotlin files that read the type may be in it, unless it holds no class at all. The note ends by saying what clears it when the task has nothing to do: `A task Gradle finds up to date writes nothing: they were then compiled from what the file holds now, and running the task with --rerun, which Gradle 7.6 and later have, writes them again.` That holds for the source sets a classpath says the compile time of; on a classpath read from a lint model the target's own source set is not among them. The class files of a directory with no Kotlin module marker are listed once for a span of work. After each sync the worker log has one line, `before the sync of <checkout> <build>, classpaths read since the sync before hold the classes of N source sets: ...`, with how many of those source sets each reason holds for; there is none when no classpath was read from a compile task since the line before.

For project dependencies reported by a sync but absent from the model, the worker uses their build outputs in this worktree and lists them as unbuilt if no outputs exist. Test fixtures include dependencies reported by a sync for both fixtures and main sources.

When models in other worktrees cover a source set, models with all library jars present take priority over models with missing jars.

A test source set also includes its module's test-fixture source directories, which the unit-test model does not list.

A lint model classifies source directories as main sources, unit tests, instrumented tests, other tests or test fixtures. The worker passes this classification to lint, just as the build's lint task does. Test fixtures compile like main sources but count as test sources for lint checks. The worker also passes the module kind to lint: a library, an application or another module built into an application. The model supplies these additional inputs:

| From the lint model | Given to lint |
|---|---|
| The main source providers' resource directories and the artifact's generated resource directories | Module resources for main-source Kotlin files, and for test or test-fixture Kotlin files once lint reports on them |
| The class outputs and libraries of a test or test-fixture model | Determine whether to supply the module's resource classes for that source set |
| `annotations.zip` of each Android library on the compile classpath | Typedefs and other annotations kept outside the library's classes |
| `coreLibraryDesugaring` and the artifact's lists of desugared methods | Full desugaring with those lists, in place of lint's default |
| `ignoreTestSources`, `ignoreTestFixturesSources` | Skip lint for the corresponding source files |

The classpath includes external jars and the module's compiled classes, including main classes for other source sets. Dependency modules contribute their built jars, or class directories when a jar is absent or older than its Kotlin module marker. Compiler output locations come from the lint model at each request. The worker caches a dependency's Kotlin module markers until the containing `META-INF` directories' modification times change.

| Cached data | Read again |
|---|---|
| Worktree wiring | When a [watched directory](#watched-directories) reports a change to the build logic or a stored model, and when a sync ends |
| A repository's worktree list | When git's worktree bookkeeping changes |
| Source-set classpath | In the background when a request arrives at least a second after the last read. Also in the background when the worktree's wiring becomes another: when a sync of any worktree of its repository ends, and when the wiring is read again after its build logic changed. A request that arrives meanwhile waits for that read |
| File attributes | When a request arrives at least a second after the last read, or immediately for watched build-logic files and version catalogs, and for a module's build scripts and its build's settings scripts when a file of the module is changed or checked. Where the platform reports no file events, build-logic files and the catalogs a model follows are read each time the checkout's wiring is looked at |
| File hashes, text and jar listings | When attributes differ |

Wiring views, source-set classpaths, cached hashes, text, jar listings and lint-model coverage are dropped after 30 unused minutes. A source-set classpath read in the background first returns its previous answer, so the first check after a rebuild can be planned with the earlier compiler session, though never with a lint model [written since it was read](#workspace-workspace). A classpath that is read on a request's own thread (the first time it is asked for, and when it is read again) lists every file of each class directory on it. When a sync of a worktree ends, each of the worktree's classpaths asked for in the last half hour is read again in the background for the wiring the sync left, one after another with each class directory listed once for all of them. A request for one of them meanwhile waits for that read, and one that comes before its turn reads it itself. A classpath read for an earlier wiring never answers. During a [stop](#guidance-session) or the planning after an edit, a class directory is listed once for all the classpaths that hold it. When a run of lint or type-resolution detekt ends, it asks whether the classpath's class directories still hold what the classpath was read with. If not, the run reports nothing, the classpath is read again at once, and the file needs another check. The question lists every file under them again, and each jar a build writes, and compares what names them, so a class written again in place is seen too. Listing 4,000 class files took about 230 ms on a machine under load, where reading one file's attributes took about 55 µs. Directory stamps include modification time, size and entry names.

### Watched directories

`DirectoryWatcher` registers directories with the JDK's `WatchService` and reads its events on one thread. It uses no native library. On Linux, the JDK uses inotify. On macOS, it polls every registered directory every two seconds.

| Watched | For | Released |
|---|---|---|
| Each build's root and `gradle/` directory, the directories of followed version catalogs and the directory of each build's stored models. On Linux, also `buildSrc` and included builds inside the checkout, including subdirectories but excluding hidden and `build` directories | Reload checkout wiring after changes not reported by session events. Request a [sync](../sync/README.md#when-a-sync-runs) as needed for files requested by sessions | When the checkout's wiring has gone unused for 30 minutes |
| `.git`, `.git/worktrees` and each directory in it | The repository's worktree list | With the worker |

On macOS, the watcher excludes `buildSrc` and included builds because polling their hundreds of directories costs several percent of a core per checkout. For checkouts with either, the worker instead looks at the build logic again when a changed file is needed: once in a span of work, such as an edit or a turn's end, for all the files needed in it, once more there for each of them that is itself build logic, and at each `check` or `format`.

The watcher registers each directory once, even if multiple registrations cover it. It includes subdirectories when registering a directory under a watched tree. If events are lost, the worker reloads the affected build logic or worktree list. If registration fails, it reloads that data at every request. `status` reports the number of registered directories.

On a repository with four builds, 1,400 modules and 16 linked worktrees, each checkout registers 10 directories on macOS, and the worktree list registers 18. Polling these directories takes about half a percent of a core. On Linux, registration includes the included builds, bringing the total per checkout to about 600.

The watcher excludes source directories because session events report source changes. It also excludes module `build` directories. A repository can have over a thousand modules in each of many worktrees. The worker reads build outputs only on request, when one attribute read per directory gives an exact result.

### Deadlines

`Timers` manages the worker's deadlines on one thread that sleeps until the next deadline. Nothing is polled while nothing waits: the one repeating deadline is the two-second look at files whose analyses a build unsettled, which is set again only while such a file waits. The retry of a failed sync waits on a scheduler of its own in `Wirings`. Events set deadlines as follows:

| Deadline | Set | Moved or cancelled |
|---|---|---|
| A run's five-minute limit | When the run starts | Set again for each JIT warm-up repeat, cancelled when the run ends |
| Worker exit after `ENTANGLER_IDLE_MINUTES` | At start | Reset by each hook event. If the deadline expires while an MCP connection is open, the worker stays running. Closing a connection resets the deadline |
| Mark an agent session idle after `ENTANGLER_AGENT_IDLE_MINUTES` | At the session's first event | Moved by each of its events, cancelled when the session is forgotten |
| Look at the files whose analyses [a build unsettled](#a-build-rewriting-a-files-classes) | Two seconds after a run comes back unsettled | Set again after each look while a file still waits |
| Close compiler sessions and cached trees unused for `ENTANGLER_SESSION_IDLE_MINUTES` | That long after each hook event and each run's end, rounded up to half a minute | Events within one half minute share a deadline |

Event-driven work with no deadline:

| Work | When |
|---|---|
| Record heap and collection time | At a hook event, when the last record is half a minute old |
| Write stats | At a hook event, when the last write is ten minutes old, and at shutdown |
| Sweep the scratch directory and the [stored models](../bin/README.md#state-on-disk) of repositories that are gone or unused | At start, and after closing compiler sessions and cached trees when the last sweep is an hour old |
| Look for a newer version | At start, and at a session start or prompt when the last version check is an hour old |

Wait limits, rate limits and cache retention:

| What | Why |
|---|---|
| Limits on a hook reply, a git command and a tool process | A bounded wait for something that may never answer |
| A build of a worktree syncs at most once in 30 minutes, an hour after a failure | A rate limit on Gradle. [Changed inputs](../sync/README.md#when-a-sync-runs) permit an earlier sync |
| The one-second reuse of file attributes and source-set classpaths | Reuse lasts until a request triggers a refresh |
| Unused cached values, sessions and results are dropped after their retention time | Release memory after the retention time |

detekt, its rules, lint and its checks use jars resolved by the project's build and reported by a [sync](../sync/README.md#what-the-model-holds). These include jars in Gradle's cache and rule jars built in a worktree. The worker downloads nothing. If analyzer jars are unresolved or missing, it skips analysis with a note. A sync resolves the jars.

The worker reads lint models with an XML parser that rejects document types.

## Stats

`Stats` records values in memory and writes them to [JSON-lines logs](../bin/README.md#state-on-disk) at shutdown and at a hook event when the last write was at least ten minutes ago. A series joins its name and dimensions with `|`. One write happens at a time, and `stats` writes before it reads and waits for a write under way, so its table never shows part of a write.

Each JSON line contains `at` (Unix milliseconds), `series`, `count`, `mean`, `highest` and an encoded HdrHistogram with two significant digits. `bin/entangle stats [hours]` merges histograms and prints count, mean, p50, p90, p99 and maximum, converting `µs` series to milliseconds.

| Series | Measures |
|---|---|
| `hook µs` by harness and event | Time inside the worker, without transport or process starts |
| `analysis µs` by analyzer, outcome and session reuse | Run time, including setup and waiting for a compiler session |
| `plan µs`, `wait for a thread µs` by analyzer | Input planning and thread-start delay |
| `requests` by analyzer and source | Memory hit, shared run, new run or skip |
| `sessions built` by analyzer and reason | `first use`, `inputs changed`, `closed idle` or `evicted` |
| `edit replies\|complete`, `edit replies\|late\|<analyzers>` | Whether analysis finished within the edit reply |
| `gap before a check µs`, `jobs under way at a check` | Idle time and concurrency |
| `sessions active within a minute`, `content bytes` | Load and analyzed content size in UTF-8 bytes |
| `tree state after a shell command µs`, `tree state at stop µs` | Checkout scans |
| `wiring at stop µs`, `planning at stop µs`, `sync wait at stop µs`, `gather at stop µs` | The steps of a stop after its scans: reading wiring, waiting for planning, waiting for syncs, waiting for analyses and collecting findings |
| `files of the session at stop`, `files planned again at stop`, `files passed unfinished at stop` | How many files a stop answered for, how many of them had their planning started by the time it replied, and how many it passed with their planning or analyses unfinished |
| `sync µs` by `the task`, `the Tooling API` or `the task after the Tooling API` | A sync of one build, by [how it was done](../sync/README.md#through-the-tooling-api) |
| `findings told`, `gradle tasks` | Findings by analyzer and task requests by verdict |
| `heap used MB`, `collecting µs per half minute` | Heap and collection time while hooks are active |

## Limits

- Shell scans include `.kt`, `.kts`, `.java`, `.proto`, `.toml`, `.gradle` and the XML resources of a source set (`src/<source set>/res/<type>/*.xml`). They list at most 5,000 files in new directories. Source reads ignore files over 1,000,000 bytes, and checkout lookup excludes `build/`.
- The worker tracks files by real path. A symlink itself belongs to no checkout, and neither do files reached through a directory symlink pointing outside the checkout.
- Lint requires built lint models, and type-aware analysis requires compiled classes. The worker does not run type-aware analysis on root-project files. It assumes a dependency's directory matches its Gradle path, so dependencies in nested builds or custom directories contribute no classes. It withholds type-aware analysis for files that need those dependencies.
- Analysis uses the module's last compiled classes for other files. Those classes omit function bodies, non-constant property initializers and annotations discarded by the compiler. The worker therefore supplies lint and type-resolution detekt with up to 96 Kotlin source files from the module that declare a referenced top-level symbol. It prioritizes explicit imports, then the file's own package, then wildcard-imported packages. Type-resolution detekt puts ahead of those the files its classes may be behind that declare a referenced top-level symbol, and compiles the file a second time with the files that declare a name the compiler could not resolve; see [planning](../analyzer-detekt/README.md#planning). Type-resolution detekt then adds whole unbuilt source sets containing referenced declarations, provided they contain only Kotlin files and fit within the remaining capacity. Next it adds source files newer than classes borrowed from another variant or worktree, and files newer than the module's own classes. Type-resolution detekt is also given every other Kotlin file its detekt task reads, without a limit, since the task reads them as source. If compilation with the additional sources fails, it retries the analyzed file alone, or for type-resolution detekt beside the files of its detekt task alone. The result cache key includes the contents of all supplied files, and for type-resolution detekt the modification time of every file its classes may be behind.
- Analysis still uses compiled classes for Java files, declarations in directories that do not match their packages, members referenced without naming a top-level declaration from their file, transitive references from the added files, and files beyond the 96-file limit. For type-resolution detekt the last four hold only of files its detekt task does not read. Sources of other source sets and modules are added only as listed above. Where those classes are older than a source file that declares a name still unresolved with the file supplied, type-resolution detekt [says so](../analyzer-detekt/README.md#classes-behind-their-sources) in place of compiler errors.
- Retained compiler sessions do not detect a Java class recompiled without rebuilding its jar.
- A run does not notice a class file overwritten in place under it when nothing is added to or deleted from its directory, no Kotlin module marker is rewritten, and the directories were last written more than two seconds before the classpath was read. The next read of the classpath, at most a second later, notices it and names a new compiler session. Gradle's Kotlin and Java compile tasks delete a class before writing it again. No listing tells apart two versions of a file with the same size written within one step of the file system's clock.
- Requests a harness sends over the MCP bridge while its worker exits can be lost because the connection still accepts them. After the bridge detects the closed connection, it sends subsequent requests to the next worker.
- Restarting the worker drops Codex's MCP connection. An open Codex session has no hooks until restarted, and session-start guidance arrives with the first turn.

See [lint](../analyzer-lint/README.md#limits) and [detekt](../analyzer-detekt/README.md#limits) for what each leaves out, and [sync limits](../sync/README.md#limits) for unsupported wiring.
