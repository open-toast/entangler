# Extensions

Place jars here to add analyzers and harnesses to this installation.

| What the jar registers in `META-INF/services` | Effect |
|---|---|
| `com.toasttab.entangler.analyzer.api.AnalyzerProvider` | The worker hosts its [analyzers](../analyzer-api/README.md#an-analyzer) |
| `com.toasttab.entangler.sync.SectionReader` | The sync runs the [reader](../sync/README.md#readers) in each synced build. The provider's `SectionParser` reads sections with the matching id |
| `com.toasttab.entangler.harness.Harness` | The worker serves the [harness](../harness-api/README.md) |

- The launcher puts every `*.jar` or `*.JAR` directly in this directory on the worker's classpath, after the installation's own jars. The worker and its syncs use the jars that were here when the worker started: run `bin/entangle stop` after adding or removing one.
- The sync adds the same jars to its readers' classpath. Reader classes run inside the synced build's Gradle. Target JVM 17 and Kotlin API 2.3, and use only the Gradle API and `sync.jar`. When the jars change, entangler invalidates the stored models and syncs the builds again.
- Compile against `lib/analyzer-api.jar`, `lib/harness-api.jar` and `sync/sync.jar` of the installation.
- If a tool half needs an isolated class loader, put its jar in a subdirectory so the launcher does not load it. Include its path in the classpath passed to `ToolPool.ask`. Its loader can access the JDK, the tool-half contract and the package containing its settings type, but nothing else from the worker. Put the settings type in a separate package in the analyzer's jar. A tool half written in Kotlin also needs the `kotlin-stdlib` jar from the installation's `tools/` in that classpath.
- [regression/extension](../regression/extension) is a sample with all three: an analyzer and its `SectionParser`, a reader in `sync`, and a tool half in `tool`.
- `bin/entangle status` lists the loaded jars. `bin/entangle update` leaves them in place, and git ignores them in a source checkout.
