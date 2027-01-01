# Sync

The sync exports analyzer coverage and inputs from Gradle. Worktrees with matching build logic share the resulting models.

## What a sync does

1. Find each tracked settings script in a checkout with a root `gradlew`. Leave nested builds with their own wrapper alone.
2. Run the root wrapper for each build, one build at a time. Retry online when a failed offline run reports an offline dependency error.
3. Apply `model.init.gradle`, which registers `entanglerModel` in every project. The task reports the project itself and one section for each [reader](#readers) that finds its analyzer wired.
4. Store the model in `sync/<repository>/<build>/<logic>.json` in the [cache directory](../bin/README.md#state-on-disk).

The sync runs the wrapper with:

```sh
./gradlew -p <build> -I <distribution>/sync/model.init.gradle entanglerModel \
  -Dentangler.classpath=<jars of <distribution>/sync and of extensions/> \
  -Dentangler.out=<scratch> -Dentangler.root=<checkout> \
  -Dentangler.stamp=<hash of the init script and jars> \
  --no-scan --no-build-cache --console=plain -q --offline
```

`<distribution>` is the installation, or `build/install/worker` in a source checkout. The tasks resolve analyzer jars, rule jars, Spotless dependencies and buf inputs without compiling project sources. The online attempt can download dependencies. Configuration can compile included build logic. Each attempt has a 20-minute limit.

### Through the Tooling API

`bin/entangle route on` enables sync through the Gradle Tooling API from the second sync of a build. The build must have Isolated Projects active and use a Gradle version listed by the [Java agent](../gradle-agent/README.md). Gradle reads only the projects that a change invalidates and returns the other models from its cache. The setting is off by default. `bin/entangle route half` [compares the two routes](#comparing-the-two-routes).

These timings were measured in one day on a 1,400-project Android build. The machine was a 128 GB Mac shared with other Gradle builds. Its 1-minute load ranged from 6 to 54.

| Sync | Through the Tooling API | By the task |
|---|---|---|
| Nothing changed | 3 to 16 s | 30 to 55 s |
| One project's Groovy build script edited, each request on the same warm daemon | 28 to 36 s, one project read again | Not measured on a matched daemon |
| The same edit, each request on a different daemon | 83 to 96 s | 72 to 97 s |
| One `.kts` build script edited, causing 125 projects to be read again | 41 to 78 s | Not measured |
| A worker's first sync of a checkout through the Tooling API | 88 to 110 s in Gradle: every project is read | Does not apply |
| The sync after a build file change interrupted a sync | One more sync of every project, 103 s when measured | Does not apply |

- Syncs were faster when nothing or little changed and the request reached a daemon that had served the build before. When each request reached a different daemon, there was no difference from the task.
- A worker restarts at every update. Its first sync of each checkout through the Tooling API reads every project.
- Receiving and writing the models took 0.4 to 1.9 s of each sync.

Each build needs RAM for a daemon of its own unless its existing daemons load the agent:

| The build's own Gradle daemons | Where a Tooling API sync runs | Memory |
|---|---|---|
| Load the agent | Those daemons, shared with shell builds and task syncs | No more than before |
| Either, with `ENTANGLER_SYNC_DAEMON=own` | A daemon the worker starts for that checkout's syncs alone, with the build's JVM arguments, the agent and an argument naming the checkout. No other build and no other checkout's sync runs in it. It ends after `ENTANGLER_SYNC_DAEMON_IDLE_MINUTES` without a sync | One more daemon of the build's size for each checkout synced in that time |
| Do not load the agent | A daemon the worker starts with the build's JVM arguments and the agent. It ends after `ENTANGLER_SYNC_DAEMON_IDLE_MINUTES` without a sync | A second daemon of the build's size. For a build of 1,400 projects with a 14 GB heap, on a 128 GB Mac, that daemon held 15.4 GB after three syncs and 27.7 GB after 88 minutes |

To load the agent in the build's own daemons, add the argument printed by `bin/entangle status` to `org.gradle.jvmargs`:

```properties
org.gradle.jvmargs=<the arguments there already> "-javaagent:<settings directory>/gradle-agent.jar"
```

- `org.gradle.jvmargs` in Gradle's user-home `gradle.properties` replaces the value in the build's own `gradle.properties`. Add the argument where the effective value is set.
- The worker keeps the jar in its [settings directory](../bin/README.md#state-on-disk). A rebuild or `bin/entangle update` leaves that directory alone. The worker replaces the jar by writing a new file beside it and moving that file into place. It never removes the jar. A JVM cannot start if its agent argument names a missing jar.
- The agent does nothing unless the JVM is a daemon of a Gradle version it lists. See [what it refuses to touch](../gradle-agent/README.md#what-it-refuses-to-touch).
- Start the worker once before adding the argument to put the jar in place.
- `bin/entangle route off|on|half` saves the setting in the [settings directory](../bin/README.md#state-on-disk). It applies at once and to every worker started later, whatever starts it. `ENTANGLER_INCREMENTAL_SYNC` in the environment of the process that starts the worker overrides the saved setting for that worker. `bin/entangle route` and `status` report the setting and whether it comes from the variable, the saved setting or the default.
- Running daemons keep their original arguments. Gradle starts new daemons for the changed arguments.

#### How a sync runs

1. The first sync of a build that no worker has synced runs the task. The root project's report identifies the Gradle version and whether Isolated Projects is active. The root project's task also writes the agent's daemon marker to `daemon-agent` beside the reports. It writes the daemon's process id and start time to `daemon`. Neither file is part of the model. Both routes store the same model regardless of which daemon answers.
   The worker keeps what that sync reported in its cache directory, with the contents of the build's and Gradle user home's `gradle.properties` and the wrapper's properties at that time. A worker started later uses it, so its first sync of the build can go through the Tooling API. A change to any of those three files discards it, and the next sync runs the task. What is kept is only a hint: each answer is checked against what Gradle itself reports, as the table below says. If the daemons' agent marker changed meanwhile, the request fails its in-daemon check before asking anything, and the task runs and reports the current marker.
2. A later sync requests the Tooling API model `com.toasttab.entangler.incremental.ProjectModel` from every project. It uses the task sync's arguments except for the task itself, and the same environment and JVM. `model.init.gradle` registers the model builder beside the task. Both use `ProjectReader` to read the project and report the same information.
3. Before requesting anything, the request checks inside the daemon that the agent is active there.
4. The worker writes the models where the task would write them and stores them as in step 4 above.

| What the worker does | Why |
|---|---|
| Keeps one connection per build for its lifetime, and names its requests with a key that is the same after a restart | Gradle keys its cache by the request and an identifier of the client's class loader that is new in each process. In a daemon with revision 2 of the agent, Gradle keys the worker's requests by the request alone, so a restarted worker's first sync reuses the cache. The key differs between installations. |
| Keeps the count of suspect entries for each build in its cache directory, and counts a request that was under way when the worker ended | A restarted worker now finds the entry of the worker before it. It asks with the same stamp, so an entry that was suspect before the restart is still asked afresh. |
| Passes the two internal options that enable the cache as system properties of that request | They change neither daemon selection nor the configuration cache entries of task runs. |
| Runs the task when one of the build's own daemons answers without the worker's agent marker | Gradle's model cache is not sound without the agent. The request fails before Gradle stores anything. The task sync reports the current daemon markers, which determine the next sync's route. |
| Runs the task while the build's daemons carry a different agent revision from the worker's. It never starts a second daemon for such a build | An update can replace the jar while daemons using the earlier revision remain alive. Their rewrites differ from those the worker was built with. The agent argument is already in their JVM arguments. A new daemon loads the new jar, and the first task sync it answers enables the Tooling API route again. |
| Runs the task after a Tooling API sync fails. It keeps that build on the task until the worker restarts. When the task sync fails as well, it keeps the build on the task only until a task sync goes through | Otherwise, the build would pay for two syncs each time. The worker's log records the cause. A failure both routes meet, such as a project that cannot be configured, is not known to be the route's: the sync says what Gradle said of the task sync, and the sync after the one that goes through asks the Tooling API again. The task runs after a failed request in either case, because what the request throws does not tell whether the task would fail too: Gradle configures the projects in another order for a request. |
| Checks every project's model against the checkout before storing any models. It checks the build script's contents when Gradle read it and the directories under `src`. A mismatch discards the sync, logs the project and the mismatch, and runs the task. A second consecutive mismatch for a build keeps it on the task | Gradle 9.9.4 sometimes keeps reusing a model from before a change. This occurred after a build script changed just before a sync and after a directory was added to `src` during syncs. |
| Reads from every Tooling API answer's root project whether Isolated Projects is active and which Gradle ran, before storing anything. If Isolated Projects is not active, or the version differs from the one known, it discards the answer, forgets what it kept of the build and runs the task | What a worker knows of a build comes from a task sync and three files. A system property in `GRADLE_OPTS`, a `gradle.properties` in the Gradle installation or an init script can turn Isolated Projects off without changing them. Gradle keys its cache by both facts, so the root project's report is always that of the request itself. |
| Names the projects whose build scripts were changed during a sync, stopped or not, when nothing else the sync reads was: the build logic, the version catalogs and the projects' `gradle.properties`. Changed is what [the file system says](#what-to-read), not a date: a script replaced by one with an earlier date is named, and a project's `gradle.properties` the file system did not vouch for as the sync began counts as changed. The next request passes `-Dentangler.again.<path>` for each, with a value it did not have before | Gradle may hold a model made from a script as it was before the write, under what the script holds now, and the script's `read` cannot tell. Each project reads its own argument during configuration, so Gradle configures those projects and the ones that use them again, and returns the rest from its cache. A file a build script reads by itself is not among what the worker knows was written. |
| Changes the sync stamp for the next Gradle request after a sync was discarded, left the reason for the request unresolved, or ran while something other than projects' build scripts was written, or while the worker cannot tell what was | Every project reads the stamp during configuration. Gradle configures every project again once and reuses nothing from before. That sync costs as much as the first one. The worker removes nothing under the build's `.gradle`. |
| Runs the task for half an hour, and no longer, after a Tooling API sync exceeds the 20-minute limit | Gradle could be waiting for a cache lock that the task also waits for. The worker cannot distinguish that from a hung request. |
| Runs the task for the next sync when a stored Tooling API model still gives the requested file a reason to sync | Otherwise, the unresolved request would trigger syncs without end. The task sync returns the build to the Tooling API route. |
| Runs a sync again at once, one time, when the Tooling API model it stored still gives the requested file a reason to sync | The task then answers for the file, and the file does not wait for the next request of its build with nothing running. A reason the second sync leaves too asks for no other until the sync inputs change, as after any sync that went through. A file named under a directory of `src` that is not there gives no reason: no sync lists a directory the project does not have |
| Cancels the request when its sync is stopped, and stores nothing | A stopped sync's result is not wanted, and every other sync waits behind it. A daemon of Gradle 9.9.4 gives a cancelled build ten seconds to end and stops itself when the build has not, which a build that is configuring projects does not. The request then ends within those ten seconds and the next sync starts a daemon. A daemon whose client is killed does the same, which is how a task sync is stopped. One stopped request on a 1,400-project build had taken 244 s to end when it was left to finish. |
| Runs the task when the build's or Gradle user home's `gradle.properties`, or the wrapper's properties, changed since the report | Those files can disable Isolated Projects or change the Gradle version. |

- The worker never enables Isolated Projects.
- It never supplies the agent or the internal options to a build that has not reported Isolated Projects active.

#### Comparing the two routes

`bin/entangle route half` sends the syncs that could go through the Tooling API one way or the other, so that the [sync log](#the-sync-log) collects comparable timings of both.

- Time is divided into 30-minute blocks aligned to the clock: block number = epoch seconds / 1800, rounded down.
- Each block is drawn for the Tooling API or the task with equal probability. The draw is a hash of the block number and the seed in `route-seed` in the settings directory, so a restarted worker draws the same way and the sequence does not follow the clock.
- Every sync that could use the Tooling API and starts in a block takes the block's route, in every checkout. A sync still running when the block ends keeps its route.
- A sync with no choice is logged as forced with its reason and does not count for either route: a worker's first sync of a build, a build without the agent or Isolated Projects, a task sync after the Tooling API did not answer, any [back-off in the table above](#how-a-sync-runs), and a Tooling API sync that asks Gradle afresh.
- A task block does not clear a suspect Tooling API entry. A task run uses a separate configuration cache entry and neither reads nor writes the Tooling API one. The changed sync stamp stays with the build, so its next Tooling API sync still asks afresh, however many task blocks came between.
- `bin/entangle status` shows the current block's route, when the block ends, and when the next block of the other route begins.

Every 10th Tooling API sync of a build that stored models is audited:

1. The task sync of the same state runs at once.
2. The worker compares the two sets of models project by project. It ignores the directory a Gradle distribution was unpacked into and the order of a lint section's variants.
3. The task's models are stored.
4. The sync's line records `audited` and `audit`: `identical`, `reordered`, `different` or `inconclusive`. `differs` lists the project paths and the names of the top-level facts whose contents differ. `reordered` lists those that hold the same in another order at any depth. Values are never recorded. Each kind is also one line in `worker.log`.

- An audit is inconclusive when a project's build script differed between the two syncs, or the task sync failed or was stopped. It is not counted, and the next Tooling API sync is audited instead. After a failed or stopped task sync, the Tooling API models are stored.
- The audit's task sync has no line of its own and does not count as a task sync. Its duration is `auditSeconds` in the audited sync's line, and that line's `seconds` include it.

#### The sync log

`syncs.jsonl` in the [log directory](../bin/README.md#state-on-disk) has one JSON line per sync, on any route and with any setting. It holds times, numbers, names and paths, and never file contents. A fact that is unknown or does not apply is left out. A line that cannot be written is dropped and changes nothing of its sync: the next line that can be written is preceded by `{"unwritten": <how many>, "since": <when the first was>, "why": <what writing it threw>}`.

| Field | What it holds |
|---|---|
| `asked`, `started`, `queueSeconds` | When the sync was requested, when it began, and the wait between them behind other syncs |
| `checkout`, `build` | The checkout and the build's directory in it, `.` for the root build |
| `trigger`, `triggerPath` | The reason for the request and the file whose analysis made it. A sync from `bin/entangle sync` has no path |
| `outcome`, `failure` | `stored`, `stopped` by a build file change, `changed` when a build file changed during the sync and nothing was stored, `unneeded` when the sync was not run because nothing it was asked for needed it any more once its turn came, or `failed` with the first line of the cause |
| `seconds` | The sync's duration |
| `routed.route` | `the task`, `the Tooling API`, or `the task after the Tooling API` |
| `routed.drawn`, `routed.forced` | Whether the sync took its block's drawn route, or the reason it had no choice |
| `routed.block`, `routed.blockRoute`, `routed.blockSeconds` | With `half`: the block number, the block's route, and the seconds from the block's start to the sync's start |
| `routed.load` | The 1-minute load average when the sync began |
| `routed.gradleSeconds` | Time in Gradle: the Tooling API request, or the task's process |
| `routed.readAgain`, `routed.reused` | Tooling API only: projects Gradle read again and projects it returned from its cache |
| `routed.gradleSaid` | Tooling API only: Gradle's configuration cache line |
| `routed.daemon`, `routed.daemonStartedForRequest`, `routed.daemonAgeSeconds` | The daemon's process id, and whether it started for this sync or how long it had been up. On the task route, the root project's task writes them to `daemon` beside the reports |
| `routed.afresh` | Tooling API only: whether the sync stamp changed since the last request, so Gradle read every project |
| `routed.named` | Tooling API only: how many projects the request named for Gradle to read again |
| `routed.first` | Tooling API only: whether this was the worker's first Tooling API request for the build since it started |
| `routed.ownDaemon` | Tooling API only: whether the request went to a daemon kept for the checkout's syncs |
| `routed.agent` | The agent revision of the build's own daemons, from the last task sync. Restart reuse needs revision 2 in the daemon that answers |
| `routed.tooling` | The first line of what happened to the Tooling API request when the task ran after it |
| `routed.discardedProject`, `routed.discardedFact` | For a sync discarded by verification: the project and whether its build script or its `src` listing disagreed |
| `routed.audited`, `routed.audit`, `routed.auditSeconds`, `routed.differs`, `routed.reordered` | The [audit](#comparing-the-two-routes) |

#### What the worker cannot verify

- The worker can verify only what it can read from the checkout: each project's build script and the directories under its `src`.
- Everything else in a model comes from the state Gradle configured: tasks, classpaths, published jars and test fixture jars, each Kotlin compile task's friend paths and source directories, the task behind each resource class, class output directories, included builds, and each analyzer reader's reports for lint, detekt, Spotless and buf.
- If Gradle keeps reusing a model from before another change, the worker stores it without knowing. Examples include changes to a script plugin, a file a plugin reads or a version catalog. The task sync has not been shown to be free of this either. Both routes use Gradle's configuration cache.
- A change the worker notices during a sync causes a fresh Gradle request next time, as described in the table. A change it does not notice is not covered.

#### What to read

| Where | What |
|---|---|
| `bin/entangle status` | The argument to add. For each synced build: the last sync route, the next sync route, the daemon, and the reason when the next route is the task. For each running sync: its route, daemon and elapsed time. For each sync requested but not started: when it was requested and which sync it waits behind. The worker runs one sync at a time. |
| `worker.log` | A line for each Tooling API sync request, naming the daemon. Each sync's line ends with its route: `by the task`, `by the Tooling API`, or `by the task after the Tooling API` when the task ran because the Tooling API did not answer. The preceding line gives the reason. |
| [Stats](../worker/README.md#stats) | `sync µs` under the same three names |
| [`syncs.jsonl`](#the-sync-log) | One line per sync with its route, timings, Gradle's reuse and any audit |

- Background refresh follows the [sync triggers and retry limits](#when-a-sync-runs).
- The worker reports each configuration failure once to sessions that changed an affected file.
- A sync stores nothing if build logic, a project's build script or a version catalog changes while Gradle runs, or if someone deletes build logic. If a request for the build detects the change, it [stops the sync](#when-a-sync-runs). So does the worker itself, which looks at the files a running sync reads every `ENTANGLER_SYNC_QUIET_MILLIS`: every build script git has, the settings scripts, the build logic and the version catalogs. The log names the file and what the file system says differs: `<file> was changed while it ran: the file system says of it another size, another time of last modification, another time of last change`. A change of a file's permissions or extended attributes gives it `another time of last change` alone and stops the sync too: so does a rewrite to the same size with the date put back, and the worker cannot tell the two apart, nor what the file held when Gradle read it. The sync it was asked for a file then follows once the changed file has gone unwritten for that long. Otherwise, the sync detects it when Gradle ends: a file it reads is no longer the file the file system showed as the sync began (the same file, size and times of last modification and last change). That tells a file replaced by one with an earlier date, and leaves alone a file that is only dated after the worker's clock. A file changed less than two seconds before the sync began, whose times a change right after could share, is compared by what it holds as well. Only on a file system that tells no such times does a file count as changed when it was modified after the sync began.
- The first sync cannot detect deletions from an included build because it did not know about that build when it started.

## Readers

The sync's own reader reports information shared by analyzers: the project's path, directory, build script, source sets, included builds, tasks, published jars, class output directories, and compile classpath information from the Android Gradle plugin's lint model tasks.

Each `SectionReader` reads one analyzer:

| Member | Contract |
|---|---|
| `id` | The key of the section in a project's `sections` |
| `owns` | Prefixes of task types registered by the plugin. The sync never creates these tasks |
| `read(ProjectReader)` | Returns a `Section`, or null if the project has not configured the analyzer. Lists tasks that only run the analyzer in `analysis` |
| `Section.entry(TaskGraph)` | The section's JSON, once the task graph is known |
| `Section.shared` | JSON keyed by id and shared by sections across projects, written once per build |

Register a reader in `META-INF/services/com.toasttab.entangler.sync.SectionReader` in a jar on the sync's classpath. The reader runs inside the synced build's Gradle process and can use the Gradle API and this module's public helpers: `ProjectReader`, `TaskGraph`, `trees`, and reflection by name (`read`, `field`, `call`). Reflection is needed because the build loads plugins through class loaders the sync cannot access. The sync's classpath is every jar in the distribution's `sync/` and in [`extensions/`](../extensions/README.md). The built-in readers are the `sync` projects nested in `analyzer-lint`, `analyzer-detekt`, `analyzer-spotless` and `analyzer-buf`. In the worker, the analyzer's `SectionParser` reads the section back.

## What the model holds

| Per project | Source |
|---|---|
| detekt version, plugins, tasks, configs, baseline, JVM target and source patterns | `dev.detekt.gradle.Detekt`, the `detekt` extension and `detektPlugins` |
| Compiler settings for each detekt task with type resolution: language and API versions, compiler arguments, opt-ins and explicit API mode | The detekt task. The detekt plugin copies these values from the Kotlin compile task for the same sources |
| Compiler plugins and options for those sources | `pluginClasspath` and `pluginOptions` of that compile task, which is the `KotlinJvmCompile` task named `compile<Compilation>Kotlin<Target>` for `detekt<Compilation><Target>`. If the classpath declares only the default scripting plugin for JVM compilations, the sync reports an empty classpath without resolving it |
| detekt and rule jars | `detektClasspath` and `pluginClasspath` of the project's first detekt task. The plugin fills these from the `detekt` and `detektPlugins` configurations |
| Lint version, config, baseline, lint-model locations and whether it also lints the projects it depends on | Android lint tasks and DSL (`checkDependencies` among it) |
| Lint check jars | The jars `lintChecks` resolves to, as the Android Gradle plugin 9.5.1 gives them to lint. A project of the build is the jar it builds and the jars it runs with |
| Lint jars | `lintTool.classpath` of the project's first lint task. The Android Gradle plugin fills this from its `androidLintTool` configuration (`com.android.tools.lint:lint-gradle`). If there is no lint task, the sync reads that configuration directly |
| Libraries and their bundled lint checks when the build script is newer than the lint model. The sync records project dependencies by name and adds `fixtures:<path>` when sources use their test fixtures. It also records the current project when sources use its own fixtures | The compile classpaths |
| Differences between the compile classpaths of an Android project's usual variant and another variant it lints, for main sources and unit tests | Both variants' compile classpaths, resolved only when the configurations behind them declare different dependencies. The sync omits a variant if Gradle cannot fully resolve its classpath |
| Spotless formats, encoding, line endings, targets, exclusions, steps, libraries, the commit a format ratchets from and the lints it leaves unreported | Spotless's extension, formats and format tasks, read with Spotless 8.12.0 |
| buf executable, config, formatting requirement and generated workspace | `bufLint`, `bufFormatCheck` and `writeWorkspaceYaml` |
| Published jars and main class directories | API-element configurations and the `main` source set |
| Jars a project offers of its test fixtures | API-element configurations with a `-test-fixtures` capability, as Gradle and the Android Gradle plugin 9.5.1 give them |
| The files whose internal declarations each Kotlin compile task lets its sources use | `friendPaths` of each `KotlinJvmCompile` task named `compile...Kotlin`, read with the Kotlin Gradle plugin 2.5.0. The sync creates these tasks. The Android Gradle plugin 9.5.1 gives the test fixtures of a variant its main classes jar, and gives its unit tests and each test suite that jar and its test fixtures jar |
| The task that generates each resource class, its variant and whether the class also holds the resources of what the project depends on | `rClassOutputJar`, `variantName` and `nonTransitiveRClass` of tasks of type `GenerateLibraryRFileTask` and `LinkApplicationAndroidResourcesTask`, as the Android Gradle plugin 9.5.1 registers them. The sync creates these tasks |
| Analyzer tasks, umbrella tasks and detekt tasks reached by `check` | Task dependencies |

Model contracts:

- Checkout paths are relative; external paths are absolute.
- What a reader cannot read produces an `unable` note. Only a failure Gradle gives for being offline fails an offline sync, so that the online retry reads it: any other failure would be the same with the network, and its note is stored by the offline sync.
- A compiler plugin option is `plugin:<plugin id>:<key>=<value>`. A checkout path in its value starts with `<checkout>/`.
- `projects` holds project wiring, with each reader's section under `sections` by the reader's id and the compile classpath facts under `compile`. `shared` holds data shared across projects, keyed by reader id: for Spotless, its serialized steps. `follows` holds catalog version keys. `format` identifies the layout; the sync does not read models in other layouts.
- The worker stores each project with when its sync ended, as `synced`, and when it began, as `began`.
- The storage directory identifies the build; each project's `umbrellas` lists task names, and `compiles` lists tasks that compile a source set's Kotlin or Java.
- A project's `builders` maps each jar offered to dependents, of its own classes and of its test fixtures, to the task that builds it. The jar of a JVM project's test fixtures is thereby made from what `compileTestFixturesKotlin` compiles, and is timed against those sources. For projects that offer jars, the sync creates tasks of type `org.gradle.jvm.tasks.Jar` to read their output locations. Under `compile`, `writers` lists lint-model writer tasks of type `LintModelWriterTask`, with the usual variant's tasks first. An analyzer that lacks such a jar or model [names the task](../worker/README.md#what-an-analyzer-says-when-it-cannot-answer).
- A project's `friends` maps each Kotlin compile task's name to its friend paths, and `fixtures` lists the jars it offers of its test fixtures as `offers` does those of its main classes. A task whose friend paths cannot be read is left out, and the worker then [takes the module's main classes as friends](../worker/README.md#workspace-workspace).
- A project's `sources` maps each Kotlin compile task's name to where the task has the sources it compiles: what the task was given through `source`, which the Kotlin Gradle plugin 2.5.0 keeps in the task's `sourceFiles`, with a tree read as its directory and not walked. Those are the Kotlin and Java source directories the Kotlin Gradle plugin or the Android Gradle plugin gave the task, whatever the build calls them, and the directories that generated sources go to.
- A project's `classpaths` maps each Kotlin compile task's name to what the task compiles against, in the task's order: the files of its `libraries`, which for an Android module begin with the SDK's jars. Reading them resolves the task's dependencies and builds nothing, and a jar or class directory of a project of the build is named whether or not it is there: the sync asks each set of artifacts Gradle 9.9.4 selected for the task in turn, and reads a set that Gradle transforms only with the Android Gradle plugin 9.5.1's `IdentityTransform`, which hands a file on as it is, as the files it is transformed from. Gradle fails that transform for a jar that is not written and has it give an empty directory for a class directory that is not, so the files are named where the task has them once they are written. A task whose libraries cannot be resolved is left out and named in `unread`, and costs the sync nothing else.
- A project's `unread` maps the name of each Kotlin compile task whose classpath the sync did not read to why: what Gradle said, such as a dependency it has not fetched while offline or a project's jar that is not built, or `the sync ran online` for every task of a sync with the network. Such a sync reads none, so that it has Gradle fetch nothing for a variant no build here has asked for. The classpaths are read by the next offline sync.
- A project's `unvisited` says why the sync read a task's classpath as Gradle resolves its `libraries` whole, and is null when it read every task set by set. Reading set by set goes through members of Gradle's own classes that are no part of its API, checked for by name and not by Gradle's version. Where one is missing, or the read fails for any other reason, that task alone is read whole, as every task was before, and then a task that compiles against a jar no build has written is in `unread`. The first reason is kept for the project.
- A project's `awaited` maps the name of a Kotlin compile task to the file a build has yet to write before the sync can read the task: one that Gradle transforms into another file, which it cannot name until the file is there. The task is in `unread` too, and the worker syncs again when it analyzes a file of the task and the awaited file is there.
- A project's `outputs` maps each compile task's name, Kotlin or Java, to the directory the task compiles into.
- Under `compile`, `resources` maps the jar of each resource class to its `task`, `variant` and whether it is `transitive`. A [resource class behind its resources](../analyzer-detekt/README.md#resource-classes-behind-their-resources) names that task.
- The root project's `gradle` holds the `version` of the Gradle that runs the build and whether Isolated Projects is active, as `isolated`.
- A project's `read` is the SHA-256 of its build script as Gradle read it. A worker stores the project under it, so a model Gradle made before the script changed is not taken for the script the checkout has now, and logs the difference. A sync that was asked for a file and stored such a model is run again at once, and not after a second one in a row.
- A project's `generates` lists annotation-processing tasks that generate sources for a source set. The sync identifies them by type: `com.google.devtools.ksp.gradle.KspAATask` from KSP's Gradle plugin 2.3.14, and subclasses of `org.jetbrains.kotlin.gradle.internal.KaptTask` from the Kotlin Gradle plugin 2.5.0. Each task's name matches its source set's Kotlin compile task name, with `ksp` or `kapt` replacing `compile`.

Trees are represented by paths and include/exclude patterns. A source directory set includes both its own patterns and its filter's patterns. A predicate, or simultaneous include patterns in both, makes the tree `inexact`; a Spotless format covering such a tree is reported as unread.

A file or directory the build worked out as it was configured is `listed`: each file of a collection that does not say what it was built from, such as a tree narrowed with `matching` or a collection narrowed with `filter`, and each of the several a provider or a callable gives. The model holds those the checkout had when Gradle configured the project, so a file made since may be one the build would work out too. What the build names is not `listed`: a path, a directory, a tree with its patterns, a provider of one of them.

### Which detekt task answers for a file

| Kind | Tasks considered |
|---|---|
| Syntax only | Those reached by `check`, or all syntax-only tasks if `check` reaches none |
| Type resolution | Those reached by `check`, plus tasks whose configs, baseline or default-config choice differ from every syntax-only task |

- For each kind, the first task by name covering the file supplies its inputs.
- A task with type resolution is reported with the Kotlin compile task that compiles against what it resolves types against, as `compile`. The detekt task keeps no reference to a compile task, only its `libraries`, so the link is read from those and never from the two tasks' names. The detekt plugin makes them from a provider of the compile task, which Gradle will not evaluate before a build has written the files, so the compile task is read from that provider: the task provider at the end of the providers it maps. For libraries given another way it is the compile task whose classpath holds every file of the detekt task's libraries but the class directories the project's own compile tasks write, nothing else, and that compiles a directory the detekt task reads. When the libraries cannot be read, as in a sync with the network, when no compile task is that one, or when several are, `compile` is null and `unknown` says why, and the compiler plugins are `unable` for the same reason.
- The worker takes what a file compiles against from the `compile` task of the detekt task that answers for it. When that task's variant is not built in the checkout, or its `compile` is not known, and a later task by name covers the file with a variant that is built, the later task answers and the note names both. A model whose detekt task with type resolution has neither `compile` nor `unknown` is from a worker that did not read them, and is synced again.
- Differing tasks of one kind prevent Gradle advice for that kind.
- Typed detekt requires lint wiring to count as a repeated task.
- Recognized analyzer tasks are assumed to do no additional work.

### Spotless steps

The sync serializes the configured step objects; the Spotless analyzer's [tool half](../analyzer-spotless/README.md#tool-half) reads them with the build's own Spotless libraries. Identical steps are stored once by content hash.

- Checkout paths are replaced with paths in the worktree being checked. Settings come from that worktree; rule jars can come from another worktree's [build outputs](../worker/README.md#workspace-workspace).
- External paths, including path strings, remain absolute. If a Gradle-cache jar or the buf executable disappears, sync again.
- A missing rule jar skips Spotless with a note. An unreadable step skips its format; a step class defined in a build script cannot be loaded outside Gradle.

### buf

The worker sends buf a workspace archive on standard input, replacing the checked file with its new content.

| Build setup | Workspace |
|---|---|
| Protobuf plugin | Generated `buf.yaml` and protobuf directories under the plugin's names |
| `buf.work.yaml`, without the protobuf plugin | Project protobuf and buf settings listed by git |
| Neither | The same files, with configuration passed as the plugin passes it |

Files come from the current worktree. Extracted dependency protobuf can come from another worktree. If missing dependencies prevent compilation, the result is degraded and reports no findings. With the protobuf plugin, the generated config is a sync-time snapshot: changing its local config skips buf until another sync. Without the plugin, the worker reads the current configuration.

When the build enforces formatting, the buf analyzer also runs `buf format` on the file. Spotless's buf step runs separately, in the Spotless analyzer. A format failure fails the check even when lint succeeded.

## Which model a worktree uses

| Identity | Inputs |
|---|---|
| Build logic | Content of root build and settings scripts, `gradle.properties`, script plugins under `gradle/`, `buildSrc`, and included builds inside the checkout |
| Sync implementation | Sync script and jar |
| Pinned tools | Catalog versions of detekt, the Compose rules and the Android Gradle plugin, and those used for Spotless's loaded dependencies and the buf executable |
| Project variant | Content of the project's build script |

Build logic includes tracked and untracked files but excludes ignored files. In `buildSrc` and an included build it also excludes files under a hidden directory, and under a `build` directory beside a build script: the directories the [watch](../worker/README.md#watched-directories) passes over. A tool's own files there come and go while Gradle runs, as the Kotlin Gradle plugin 2.5.0's `.kotlin/sessions/*.salive` does, and a checkout that does not ignore them would otherwise never keep a model. Lines that include projects do not count toward settings-script identity. Included builds and pinned catalog keys come from the newest stored model; a build included from outside the checkout does not count. A model holds the analyzers' jars as Gradle resolved them, so a worktree whose catalog pins another version needs a model of its own.

The worker uses the matching model, or the newest model if none matches. Each model keeps up to three project entries keyed by build-script content. Storing a model removes other models for that build that have received no sync for 14 days. A repository's models are all removed when its main checkout is gone, or when no worker has synced or read them for 14 days.

## When a sync runs

| Trigger | Scope |
|---|---|
| `bin/entangle sync [<path>]` | Every eligible build in the checkout, immediately |
| A changed file, `check` or `format` | Background sync of builds whose wiring is outdated for that file, and of the build of a detekt task that [may read the file](../analyzer-detekt/README.md#planning) when the file is not known to have been there as the task's files were listed |
| A sync that ran with the network, because Gradle had a dependency to fetch, and stored a model | One sync of the same build without the network, right behind it, which reads the compile classpaths the first left `unread`. It is not run when another sync of the build already waits, is never run again with the network, and is not followed by another. When Gradle fails it or it stores nothing, the model the first stored stays and the build's last sync is still the first. When it [breaks off](#after-a-sync-that-failed), the model stays too and the build's last sync is one that failed. The sync log names its trigger `a sync with the network left compile classpaths unread` |
| A change to the build logic that no session made, such as a `git pull` or an edit in an IDE | Background sync of builds whose wiring is outdated for the files sessions have asked about in that checkout. The worker [watches](../worker/README.md#watched-directories) the directories of the build logic |

A build is outdated when its logic lacks a matching model or the project's script differs. A directory absent from the model is called `X is not synced` only when `X/build.gradle(.kts)` or the build's settings script was modified after the sync.

Background syncs run one at a time across all checkouts. When a sync goes through and a file it was asked for still waits on one for the same reason, no other is asked for that reason until the sync inputs change (build logic, the module's build script, the settings script or the module's source sets): the file's analysis says what the sync left as it is. A reason that arises after a sync is synced for at once. What a sync left as it is is stored beside the model it read, as `<build logic>.standing`, so a worker started later asks for no other sync either. Each entry names the stored model file it holds of, by device, inode, size and times, and a worker started later takes it only while the model is that file: once any sync has stored the model again, from this worktree or another, the entry is ignored and the reason is synced for. It is deleted with that model. After a sync that failed, [the worker tries again by itself](#after-a-sync-that-failed). A sync that stores nothing because files changed can be retried. Session starts, reads, shell paths and status do not start syncs. Gradle output is appended to `sync.log` in the [log directory](../bin/README.md#state-on-disk).

### After a sync that failed

A sync fails when Gradle exits with an error or cannot be run. While its inputs stay as they were, the build is left to rest before it is synced again, longer with each failure in a row:

| Failures in a row | Rest after the sync ended | Who syncs again |
|---|---|---|
| 1, when Gradle said `Timeout waiting to lock`, as Gradle 9.9.4 does of a lock another of its processes held | 15 seconds | The worker, when the rest ends, if the file the sync was asked for still needs one |
| 1 | 1 minute | The worker |
| 2 | 5 minutes | The worker |
| 3 | 20 minutes | The worker |
| 4 or more | 1 hour | A changed file, `check` or `format` after the rest |

- A change to the sync's inputs allows a sync at once, as after any sync.
- The rest holds for a file of another module of the build too, while the build logic is the same and the file system shows that neither that module's build scripts nor the build's settings scripts were changed since the failed sync began: each is the same file, of the same size, last modified and last changed at the same times. A script changed less than two seconds before that sync began, one git does not have, and one on a file system that tells no such times count as changed, and the build is synced for the file at once.
- A sync from `bin/entangle sync` that fails is not tried again by the worker and read nothing for a module, so the next changed file, `check` or `format` syncs the build at once. Only while git cannot list the build logic does the build rest for a file whose module's scripts are unchanged, as after any failure. `bin/entangle status` says of it `failed at <time> (<what Gradle said>) and is tried again only for a file of the build changed or checked`.
- A sync the worker is not set to try again is never said to be tried again at a time. That is so after four failures in a row, and after the sync without the network that follows one with it broke off: both are `tried again for a file of the build changed or checked after <time>`.
- A sync that breaks off for something other than what Gradle answered, such as git failing as it begins, counts as one that failed, with what was thrown as what went wrong. The log says `sync of <checkout> <build>: broke off: <what was thrown>`, and nobody is left waiting for it.
- Until a sync goes through, a file that waits on it is [told](../worker/README.md#what-an-analyzer-says-when-it-cannot-answer) when the sync failed, the first line of what Gradle said and when it is tried again. `bin/entangle status` shows the same for each build of the repository's worktrees.

For each build in a worktree, at most one sync runs and one waits:

| A request arrives while | What happens |
|---|---|
| A sync of the build waits | Nothing: the waiting sync reads the current files when it starts. It starts once the build files it reads have gone unwritten for [two seconds](../bin/README.md#settings), going by when the file system last changed each, which a file replaced by one with an earlier date does not escape and a file dated ahead does not prolong, at once when a check or a stop waits on it, and ten seconds after it was asked for at the latest. When its turn comes and no file it was asked for needs it any more, it is not run |
| A sync of the build runs with unchanged inputs | The worker remembers the request once and retries it when the sync ends. It queues another sync only if the build is still outdated for the requested file |
| A sync of the build runs and its inputs have changed | The worker stops the sync, kills Gradle and its child processes, and stores nothing. The remembered request then queues a replacement sync using the current files |

A running sync's inputs have changed if any of these conditions apply:

- A build-logic file has been deleted.
- A build-logic file, version catalog, settings script or build script for the requested module is no longer what it was when the sync started, told as a sync tells it when Gradle ends.
- The requested module's scripts or source sets differ from the sync's requested inputs.

Requests waiting for a build also wait for the sync that replaces a stopped one.

## Changing the plugin

The distribution bundles the init script, the sync's jar and the readers' jars in `sync/`. The plugin targets JVM 17 and Kotlin API 2.3 and reads other plugins through reflection.

| Tests | Coverage |
|---|---|
| `sync/src/test`, `analyzer-*/sync/src/test` | The generic reader and each analyzer's reader against plugin stand-ins; `check` enforces 95% line coverage in each module |
| `worker/src/test` | TestKit builds with real plugins, including configuration cache and isolated projects |

Tests run on the wrapper's Gradle only.

## Limits

- detekt 1.x tasks are not recognized.
- A rule jar produced by a project in the build is used as built in a worktree. Until a worktree builds it, analysis is skipped with a note.
- Lint classpath discovery depends on private Android Gradle plugin task properties and the `androidLintTool` configuration.
- Spotless supports UTF-8 here. Git-derived line endings become `\n`.
- With the protobuf plugin, buf before 1.32.0 has an unsupported workspace layout.
- Lint task recognition does not require a task to be reachable from `check`.
- `generates` excludes KSP 1 tasks because their type has not been verified against a plugin version. It also excludes Java compile tasks that run annotation processors: identifying those requires creating each task and resolving its processor path.

[Worker limits](../worker/README.md#limits) cover file discovery and type-aware analysis.
