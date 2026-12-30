# Extensions

Jars placed here add analyzers and harnesses to this installation.

| What the jar registers in `META-INF/services` | Effect |
|---|---|
| `com.toasttab.entangler.analyzer.api.AnalyzerProvider` | The worker hosts its [analyzers](../analyzer-api/README.md#an-analyzer) |
| `com.toasttab.entangler.sync.SectionReader` | The sync runs the [reader](../sync/README.md#readers) in each synced build, and the provider's `SectionParser` with the same id reads its sections |
| `com.toasttab.entangler.harness.Harness` | The worker serves the [harness](../harness-api/README.md) |

- The launcher puts every `*.jar` or `*.JAR` directly in this directory on the worker's classpath, after the installation's own jars. The worker and its syncs use the jars that were here when the worker started: run `bin/entangle stop` after adding or removing one.
- The sync adds the same jars to the classpath its readers load from. A reader's classes run inside the synced build's Gradle, so they target JVM 17 and Kotlin API 2.3 and use only the Gradle API and `sync.jar`. A change to the jars makes the stored models out of date, and the builds are synced again.
- Compile against `lib/analyzer-api.jar`, `lib/harness-api.jar` and `sync/sync.jar` of the installation.
- A tool half that needs an isolated class loader is not loaded from here. Put its jar in a subdirectory, which the launcher does not read, and pass its path in the classpath given to `ToolPool.ask`. Its loader can access the JDK, the tool-half contract and the package containing its settings type, but nothing else from the worker. The analyzer's jar holds the settings type in a separate package. A tool half written in Kotlin also needs the `kotlin-stdlib` jar from the installation's `tools/` in that classpath.
- [regression/extension](../regression/extension) is a sample with all three: an analyzer and its `SectionParser`, a reader in `sync`, and a tool half in `tool`.
- `bin/entangle status` lists the loaded jars. `bin/entangle update` leaves them in place, and git ignores them in a source checkout.
