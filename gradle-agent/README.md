# Gradle agent

A Java agent for the Gradle daemon that serves a [sync through the Tooling API](../sync/README.md#through-the-tooling-api). Gradle 9.9.4 can cache Tooling API models per project and rebuild only the projects a change invalidates, behind two internal options. On a large Android build that cache fails in two ways. The agent rewrites four Gradle classes as the daemon loads them so that an official, unmodified distribution works.

## When it is used

The worker adds the agent to the JVM arguments of the daemon it starts for such a sync, with a file for the agent's record, and passes the two options:

```sh
-javaagent:<distribution>/agent/gradle-agent.jar=<logs>/gradle-agent.record
-Dorg.gradle.internal.isolated-projects.caching=tooling
-Dorg.gradle.internal.isolated-projects.configure-on-demand=tooling
```

- This is on by default for a build that reported Isolated Projects active on a Gradle version the agent lists. Gradle reads the two options only in such a build, and neither they nor the agent turn Isolated Projects on.
- A daemon is reused only by a client that asks for the same JVM arguments, so a developer's own builds never run in a daemon with the agent.
- In a build that does not cache models per project, both rewrites leave Gradle's behavior as shipped: each asks Gradle whether the cache is in use before doing anything. This holds in a daemon with the agent whose build has Isolated Projects off.

## What it changes

| Class | Change | Why |
|---|---|---|
| `DefaultCompatibilityRuleChain`, `DefaultDisambiguationRuleChain` | Adds a static method that returns the `InstantiatingAction` inside one of the chain's `ValidatingAction`s | The codec below needs it, and the wrapper and its field are private |
| `ImmutableAttributesSchemaCodecKt` | `writeStrategy` passes each rule through an added method before deciding how to write it. In a build whose `BuildModelParameters.isCachingModelBuilding` is true, the method unwraps a chain's rule | The codec writes only a bare `InstantiatingAction` as a rule class and parameters. It stored a wrapped rule as an opaque object, and reading that back failed every update with `Class KotlinUsages.KotlinUsagesCompatibility is private` ([gradle/gradle#40350](https://github.com/gradle/gradle/issues/40350)). The stored form is the one Gradle already reads |
| `DefaultBuildTreeLocalComponentProvider` | `createLocalComponentState`, which runs under the project's lock, passes its result through an added method. When the provider's cache is `ConfigurationCacheAwareLocalComponentCache`, the method asks each artifact the project offers for its file | Gradle stores a project's resolution state outside the lock, on the consumer's thread. Storing an artifact asks for its file, which can create a task while the project's own thread creates tasks, and a cold store sometimes failed with `ConcurrentModificationException`. The files asked for are exactly the ones the store asks for next |

- The agent holds no Gradle source or classes. Each change is written as ASM instructions and adds to the class as loaded.
- A failure inside an added method returns what Gradle would have used, so the build proceeds as it does without the agent.

## What it refuses to touch

| Case | The agent |
|---|---|
| A JVM whose command is not `org.gradle.launcher.daemon.bootstrap.GradleDaemon <version>` | Registers nothing |
| A daemon of a Gradle version not in `KnownGradle.kt` | Registers nothing |
| A class it does not name | Leaves it alone and records nothing |
| A named class whose SHA-256 differs from the one the change was written for | Leaves it alone |
| A named class whose rewrite throws, or does not find exactly the instructions it changes | Leaves it alone |

It never throws into the JVM: the daemon starts and every class loads whatever happens in the agent.

## The record

With a file argument, the agent appends one line per decision, each starting with the daemon's process id:

```text
745 active: Gradle 9.9.4
745 changed org/gradle/composite/internal/DefaultBuildTreeLocalComponentProvider
745 unchanged org/gradle/api/internal/attributes/DefaultCompatibilityRuleChain: its bytes are <hash>, not the known <hash>
812 inactive: Gradle 9.9.5 is not a version this agent knows
```

The worker reads the lines from the last `active` or `inactive` one on. If that line is `inactive`, or an `unchanged` line follows it, the worker throws the sync's models away and runs the task. A class is rewritten when the daemon first loads it, so a daemon that only served a cached result records fewer than four `changed` lines.

## Adding a Gradle version

Add the version to `KnownGradle.kt` with the SHA-256 of each class in that distribution, and to the resource `versions`, which the worker reads from the jar to decide whether a build's Gradle is one the agent knows. If a class changed, read the new bytecode before reusing its rewrite. The tests run against the distribution of the Gradle that runs this build, and fail when that version is not listed.

The jar carries ASM and the Kotlin standard library, on the daemon's system class loader. Gradle's own class loaders do not delegate to it, so neither reaches build logic. The agent is compiled for JVM 17, the oldest JVM a Gradle 9 daemon runs on.
