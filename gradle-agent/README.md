# Gradle agent

A Java agent for a Gradle daemon that serves a [sync through the Tooling API](../sync/README.md#through-the-tooling-api). Gradle 9.9.4 can cache Tooling API models per project and rebuild only the projects a change invalidates, behind two internal options. On a large Android build that cache fails in two ways. The agent rewrites five Gradle classes as the daemon loads them so that an official, unmodified distribution works, and so that a worker finds Gradle's cache again after it restarts.

## When it is used

A daemon loads the agent in one of two ways:

| How | Which daemons |
|---|---|
| The argument that `bin/entangle status` prints is in `org.gradle.jvmargs` | Every Gradle daemon started with those arguments, for any build and any Gradle version |
| The worker adds the argument to a sync through the Tooling API, because the build's own daemons did not report the agent | A daemon of the worker's own, beside the build's |

See [the cost of the second](../sync/README.md#through-the-tooling-api). The worker passes the two options with each such sync, and only then:

```sh
-Dorg.gradle.internal.isolated-projects.caching=tooling
-Dorg.gradle.internal.isolated-projects.configure-on-demand=tooling
```

- Gradle reads the two options only in a build with Isolated Projects active, and neither they nor the agent turn Isolated Projects on.
- In a build that does not cache models per project, both rewrites leave Gradle's behavior as shipped: each asks Gradle whether the cache is in use before doing anything. This holds for a developer's own builds in a daemon with the agent.

## The marker

In a daemon where it is at work, the agent sets the system property `entangler.gradle.agent` to its revision, a number that changes whenever the rewrites change. The task sync writes the property beside its reports, which tells the worker whether the build's own daemons have the agent. A sync through the Tooling API reads it again in the daemon it lands on and asks for nothing unless it is the revision of the worker's own agent jar.

| The daemon that answered the last task sync | The next sync |
|---|---|
| Is marked with the revision of the worker's jar | Goes through the Tooling API in the build's own daemons |
| Is not marked | Goes through the Tooling API in a daemon the worker starts with the agent |
| Is marked with an earlier revision that the jar's `serves` resource lists | Goes through the Tooling API in the build's own daemons. Those daemons lack what later revisions added: a daemon of revision 1 does not [key the cache by the action](#what-it-changes) |
| Is marked with another revision | Runs the task. An update replaced the jar while that daemon was running. A daemon started since loads the new jar, and the first task sync it answers turns the route back on |


## What it changes

| Class | Change | Why |
|---|---|---|
| `DefaultCompatibilityRuleChain`, `DefaultDisambiguationRuleChain` | Adds a static method that returns the `InstantiatingAction` inside one of the chain's `ValidatingAction`s | The codec below needs it, and the wrapper and its field are private |
| `ImmutableAttributesSchemaCodecKt` | `writeStrategy` passes each rule through an added method before deciding how to write it. In a build whose `BuildModelParameters.isCachingModelBuilding` is true, the method unwraps a chain's rule | The codec writes only a bare `InstantiatingAction` as a rule class and parameters. It stored a wrapped rule as an opaque object, and reading that back failed every update with `Class KotlinUsages.KotlinUsagesCompatibility is private` ([gradle/gradle#40350](https://github.com/gradle/gradle/issues/40350)). The stored form is the one Gradle already reads |
| `DefaultBuildTreeLocalComponentProvider` | `createLocalComponentState`, which runs under the project's lock, passes its result through an added method. When the provider's cache is `ConfigurationCacheAwareLocalComponentCache`, the method asks each artifact the project offers for its file | Gradle stores a project's resolution state outside the lock, on the consumer's thread. Storing an artifact asks for its file, which can create a task while the project's own thread creates tasks, and a cold store sometimes failed with `ConcurrentModificationException`. The files asked for are exactly the ones the store asks for next |

| `DefaultBuildTreeActionExecutor` | `payloadHashProvider` passes the payload through an added method before it is hashed for the configuration cache key. For a client action whose serialized form holds the string `entangler.stable-key`, the method returns that string and the SHA-256 of the serialized action. Every other payload is returned as it is | Gradle hashes a client's action together with an identifier the client gives its class loader anew in each process. A worker that restarted found none of what Gradle had cached for it, and its first sync of each checkout read every project. Only the worker's own action holds the string, so every other client is keyed as shipped. Since revision 2 |

- The agent holds no Gradle source or classes. Each change is written as ASM instructions and adds to the class as loaded.
- A failure inside an added method returns what Gradle would have used, so the build proceeds as it does without the agent.

## What it refuses to touch

The agent decides once, when the JVM starts. It reads the five classes from the distribution's jars, compares each with the SHA-256 its rewrite was written for, and rewrites each on trial.

| Case | The agent |
|---|---|
| A JVM whose command is not `org.gradle.launcher.daemon.bootstrap.GradleDaemon <version>` | Registers nothing and sets no marker |
| A daemon of a Gradle version not in `KnownGradle.kt` | Registers nothing and sets no marker |
| A distribution in which one of the five classes is missing, differs, or is not rewritten cleanly | Registers nothing and sets no marker |
| A class it does not name | Leaves it alone |
| A named class that differs when the daemon loads it, or whose rewrite throws | Leaves it alone |

- It never throws into the JVM: the daemon starts and every class loads whatever happens in the agent.
- It prints nothing.
- A JVM takes about 45 ms longer to start with the agent when it is not such a daemon, and about 85 ms longer when it is, measured over 15 starts each on a Mac at a load of 12.

## The record

The agent keeps no record unless its argument names a file, as in `-javaagent:<jar>=<file>`. It then appends one line per decision, each starting with the daemon's process id:

```text
745 active: Gradle 9.9.4
745 changed org/gradle/composite/internal/DefaultBuildTreeLocalComponentProvider
812 inactive: Gradle 9.9.5 is not a version this agent knows
```

Daemons may share a file. A daemon that finds the file larger than 64 KiB starts it over. A class is rewritten when the daemon first loads it, so a daemon that only served a cached result records fewer than five `changed` lines.

## Adding a Gradle version

Add the version to `KnownGradle.kt` with the SHA-256 of each class in that distribution, and to the resource `versions`, which the worker reads from the jar to decide whether a build's Gradle is one the agent knows. If a class changed, read the new bytecode before reusing its rewrite. When a rewrite changes, raise `REVISION` in `Agent.kt` and the resource `revision` together. List an earlier revision in the resource `serves` only when a daemon marked with it still rewrites everything the model cache needs to be sound in the same way. The tests run against the distribution of the Gradle that runs this build, and fail when that version is not listed.

The jar carries ASM and the Kotlin standard library, on the daemon's system class loader. Gradle's own class loaders do not delegate to it, so neither reaches build logic. The agent is compiled for JVM 17, the oldest JVM a Gradle 9 daemon runs on.
