# detekt analyzer

Runs detekt on one Kotlin file using the settings from the project’s detekt task covering that file. Two analyzers share one class loader: `detekt` runs without type resolution; `detekt-tr` resolves types against the module's classpath.

| Half | Sources | Runs in |
|---|---|---|
| Planning: `DetektAnalyzer`, `Variants`, `Unbuilt`, `Behind`, `Resources`, `CompilerErrors`, `DetektBaseline` | `src` | The worker's class loader |
| Settings: `DetektSettings` | `src`, package `settings` | The worker's class loader, shared with the tool half |
| Tool: `DetektTool`, `CompilerPlugins` | `tool`, built as `analyzer-detekt-tool.jar` | A class loader over the detekt jars the build resolved |

See the [analyzer API](../analyzer-api/README.md#the-two-halves-of-an-analyzer) for communication between the halves.

## Planning

The detekt task covering the file supplies its configuration files, baseline, default-config choice and JVM target through [sync](../sync/README.md#which-detekt-task-answers-for-a-file). The baseline is a [slice](../worker/README.md#baselines-and-git) of the task's baseline containing ids with the same file name.

Setups are cached by mode, rule jars, configs, default-config choice, classpath and JVM target. With type resolution, the key also includes compiler arguments, plugins and plugin options.

Worktrees with the same rules and build outputs share a setup because setups belong to a configuration and classpath.

With type resolution:

- The file uses the compiler settings of the Kotlin compile task for its sources: language and API versions, compiler arguments, opt-ins, explicit API mode and compiler plugins.
- The file may use the internal declarations of the classes the worker [found to be its compile task's friends](../worker/README.md#workspace-workspace), passed as `-Xfriend-paths`.
- Every other Kotlin file the file's detekt task reads is supplied as source, however many there are, because the task reads them as source. A rule that asks where a declaration comes from is then answered as in the build: source for a file of the task, compiled classes for everything else. The file resolves against them ahead of the classpath, so a change to one of them is seen before it is compiled.
  - The files are listed by the same walk of a directory that serves the files a source set's classes are made from, once per task for a [stop](../worker/README.md#guidance-session), and at each plan otherwise. The result cache key includes a hash of what all of them hold, so a change to any of them analyzes the file again.
  - A plan hashes a file without reading it when the file system shows that it holds what it held when the worker last read it: it has the same device and inode numbers, size, modification time and status change time. No program can set the status change time, and every write to a file moves it. A write within one step of the file system's clock could leave it as it was, so a file read less than 2 seconds after its status change time is read again at the next plan. A stop after which no file of the task changed therefore reads none, and one after a change to one file reads that file. This relies on the file system stamping every write with the machine's clock, which a clock set back, a network file system with a clock of its own and a write through a shared memory mapping can break. Where a file system reports no status change time, every file is read at every plan.
  - What the files hold is read when a run starts, and each is checked against the hash its plan has. If one holds something else by then, the run does nothing and returns `FAILED`, unsettled and outrun, with a note that names the file: its result would otherwise be kept under the hash of files it was not run beside. The worker [plans the file again at once](../worker/README.md#a-file-written-between-a-plan-and-its-run). The next request plans the file again.
  - What the task's files declare at the top level is not also read from the classes a build compiled of them. The tool hides the class each file's top-level declarations compile to, by package and name, in the class directories on the classpath. Otherwise a function whose signature a source file changed is two functions to the compiler, and a call that fits both resolves to the compiled one. A copy in a jar, a file of a class several files make up and the copy of a file supplied from outside the task are not hidden ahead of time: which of those are supplied differs from file to file, and a setup that is to hide another set of classes has to be built again. The tool half instead [looks at what the file's references resolved to](#tool-half) and hides such a copy once one has won. A setup that has resolved against a copy it is now to hide is built again. When the compiler keeps what its libraries are searched through where the tool does not find it, nothing is hidden, and every result of that setup names the findings that depend on it as not checked, which the agent is told once for the module.
  - Java files are not supplied. With detekt's default includes the task does not read them as source either. A task whose includes admit Java files does, and is not matched. Kotlin scripts (`.kts`) under the task's source directories are not supplied.
- Up to 96 more Kotlin files, which the detekt task does not read, are supplied as source, a limit set by [what a supplied file costs](../bench/README.md#sources-read-beside-a-file). Of the files outside the task's own, only those supplied are read. They are taken in this order:
  1. Files the classes may be behind (those of 3 and 4, and the Kotlin files git says the checkout has changed in the other source sets on the classpath) that declare at the top level a name the target file uses, in a package it would find the name in.
  2. Files in the module that the target file references by name.
  3. Files listed in the classpath model as newer than the classes borrowed from another worktree.
  4. The module’s Kotlin files modified since its classes were compiled, and the Kotlin files of each other source set on the classpath written no earlier than the oldest of the files the classpath has of its classes, whatever git says of them. They are found under what a sync read the set's compile task to compile, else under its source directories. For classes borrowed from another worktree, that worktree's copy of the file must also differ, be missing, or be no older than the classes. A class directory the Kotlin compiler left no marker in, as the Java compiler's is, is timed by its class files: the oldest of them is the time compared with. Since a build may leave a class it need not compile again, a source written after that class is supplied though its own class is newer.
  - A plan hashes these files and a run reads them, as with the task's own. A run that finds one written since its plan does nothing and says `<file>, which the file is read beside, was written while the file waited to be analyzed`.
- The files a source set's classes are made from are listed by walking their directories, for this and for the check of [other variants](../worker/README.md#findings). One walk of a directory serves every plan of a [stop](../worker/README.md#guidance-session), as does one reading again of a module's classpath, and nothing is kept between plans otherwise. A plan asks for the directories of every source set on its classpath together, and the worker walks eight at a time.
- If the compiler then reports an unresolved name, and a file not among those supplied declares that name outside every function body, the target is compiled once more with such files ahead of the others, up to the same limit. The files looked at are those the classes may be behind and those under the classpath's source directories that declare a top-level name the target uses. The second answer is the result, and the compile check for other variants uses the same files.
- The result cache key includes the modification time of every file of 3 and 4 and of every changed file of 1, not only of those supplied.
- The compiler session resolves only packages on its classpath. A file that imports a package declared only in the supplied sources stays `DEGRADED`.
- If unresolved names come from a source set listed as [unbuilt](../worker/README.md#workspace-workspace) in the classpath model, the file’s result is `DEGRADED`. The verdict lists those source sets and holds no compiler error, reported or kept for `check` to print: the compiler had not all the file compiles against. Its note starts `not built here:` and names each source set and its Gradle compile task.
- For an unbuilt source set with annotation-processed sources, the verdict also lists the source set if the file has an unresolved name with no matching file at the expected location in the classpath’s source directories. A generated Dagger component is one example. A typo in such a file also produces a not-built result. The named task’s output distinguishes missing generated code from a typo.
- A file in a built source set with generated sources keeps its result. If an unresolved name has no matching source file and belongs to the module, the note and the first reported error for such a name explain that no source file declares it and identify the task that would generate it. This applies to unqualified names from the file’s package and imports from packages present in the module’s sources. It does not apply to a name that a Kotlin file declares at the top level in a source directory of the module or of any source set on the classpath, built or not, in a package the file would find it in. Nor does it apply to a name a library the file compiles against declares where the file would find it, such as a function named where a type belongs: the [tool half](#tool-half) reads that from the libraries' own files.
- If a name is still unresolved after that, and a source file of another source set whose classes are [behind that file](#classes-behind-their-sources) declares it, the file's result is `DEGRADED` with no compiler errors, reported or kept. Its note starts `not analyzed yet:` and names the source set, the file, the name and the Gradle task that compiles the source set. It then says what happened to the file: `Read as source, <file> did not give the compiler <name>`, followed by `the compiler knows a package from the classes it has of it, and has none of <package>` when the compiler could not resolve the package in the import of the name, else by the first compiler error the file has of its own when it has one. Or `<file> was not among the <count> files read as source`, with the number that were read.
- A file with compiler errors is `DEGRADED`. Its verdict retains every error for `check` to print. For unconfirmed errors, it explains why the build may not report them: uncertain compilation inputs, missing or changing classes, or code the build may still need to generate. The analyzer confirms errors and reports them as `kotlin` findings when the synced build matches the checkout, the classpath was read from the file's compile task or a lint model covers the sources, and the classpath stayed unchanged during the run. If the build may still need to generate code and the file has an unresolved reference, the analyzer reports no compiler findings for that file.
- If a run fails or finds compiler errors while the classpath changes, it returns `FAILED`, marks the result unsettled and reports no results for the file. A changed classpath stamp or removed entry indicates that a build was rewriting classes. The file needs another check.
- A result is kept only for classes the run can be shown to have read. What names a classpath names each file of its class directories, and each jar a build writes, by the time the file system last changed it, and a write within one step of the file system's clock could leave that time as it was. So a plan whose classpath has something changed less than two seconds before it was listed first reads the classpath again, and if that still holds is a run that does nothing: `FAILED` and unsettled, with the entry for the worker to [watch and plan the file again](../worker/README.md#a-build-rewriting-a-files-classes). The same holds for the classpath of each other variant the file is compiled for. `entangle check`, which nothing plans again for, waits until the listing can answer, two seconds at most, and analyzes the file once more.
- A run that ends well returns the same result if a class directory on its classpath [no longer holds](../worker/README.md#workspace-workspace) what it held when the classpath was read. A kept setup does not notice a class added, deleted or compiled again, so the next check uses a new setup.
- If a file compiles for the usual variant but references a package containing a class only on that variant’s classpath, the analyzer also compiles it for each other variant whose compile task a sync read to compile the file. Errors from those variants become `kotlin` findings naming the variant. A variant whose classpath is not all there and built here, or that has classes of the module or of a module it uses that are not newer than every file they are made from, is not compiled for: the result's note starts `not checked for` and names the variant, what is not built and the task that builds it, and the verdict carries it as [unchecked](../worker/README.md), which holds nothing up.

### Classes behind their sources

The compiler resolves another source set's declarations from its compiled classes: the module's main sources for a test, its test fixtures, and the main sources and test fixtures of the modules it uses. It knows a package of the file's own source set from that set's compiled classes too, so a file there in a package added since they were compiled is not found by its import, though it is supplied as source. Those classes can be older than their sources, as when a file of both source sets changes in one turn. An unresolved name is then no error of the analyzed file. The analyzer first supplies the declaring file as source, as described under [Planning](#planning). This answer is for what remains: a file in a package the classpath has no class of, or more declaring files than are supplied.

| Step | What is read |
|---|---|
| Candidate files | Kotlin files under the source directories of the [source sets the classpath lists as built](../worker/README.md#workspace-workspace), and of the analyzed file's own source set when a sync read its compile task's classpath, that declare at the top level a name the analyzed file uses: in its own package, in a package it imports whole, or along an import's path. Also the files the classes may be behind, among them the Kotlin files under those directories that git says the checkout has changed |
| Declaration | A candidate declares the unresolved name outside every function body: at the top level, as a member of a class, object or interface, or as a constructor property |
| Behind | The candidate was written after the source set's classes were compiled. For classes borrowed from another worktree, that worktree's copy of the file must also differ or be newer than the classes. Or, whenever it was written, the candidate declares the name at the top level in the package its directory is named for, and the analyzed file imports the name from that package |

- The first candidate that passes for a source set gives the note its file and name. Each source set is named once.
- The verdict holds none of the compiler errors. Errors on other lines can follow from the unresolved name, and no rule here tells those apart from the file's own, so the file's own errors are reported once the classes are compiled and the file is checked again.
- Candidate files are found by reading only the directories along the packages the analyzed file names, and only when the compiler reports an unresolved name. The files git says have changed are part of the result cache key, so a later edit to one of them analyzes the file again.
- The first error of the declaring file is asked of the tool half with that file as the one analyzed, beside the same sources.

### Resource classes behind their resources

The compiler resolves `R.string.name` from the resource class a build generated, which no source file can stand in for. A variant's class can be older than a resource file, as when only another variant was built since. The result is then `DEGRADED` with no compiler errors, reported or kept. Its note starts `not analyzed yet:` and names the resource class, the file, the name and the task that generates the class.

| Step | What is read |
|---|---|
| Resource classes | Each jar on the classpath that a [sync](../sync/README.md#what-the-model-holds) named the generating task of: the module's own and those of the modules it uses |
| Field | The jar has no field of the unresolved name in a class named `R$<type>` |
| Resource directories | Those the lint model of the class's variant lists for the module's main sources, or `src/main/res` without such a model. A class that also holds the resources of what its module depends on is read against the directories of the other resource classes on the classpath too |
| Behind | A file under those directories was written after the jar and declares the name |

A file declares these names, with every character a field's name cannot have as an underscore:

- In a `values` directory: each `name` attribute, and for an attribute of a styleable `<styleable>_<attribute>`.
- In any other directory: the file's name before its first dot.
- In any XML file: each id after `@+id/`.

The classpath stamp includes when each resource class jar was written, so a class generated again is analyzed in a new compiler session.

## Tool half

`DetektTool` runs detekt on in-memory Kotlin content using the build's rules, suppression, path filters and baseline matching.

- Cache setups by configuration, plugins and compiler inputs. Requests within a setup take turns, with or without type resolution, so one thread at a time is inside its compiler session. Requests in different setups run concurrently.
- Rebuild a failed setup on its next request.
- Reread a rebuilt classpath jar before creating a setup that uses it, the first time and when a setup is built again to hide a compiled copy. This clears the jar’s old entries for every setup in the process. Wait for setup creation to finish and block new setup creation during the reread.
- Fail a request whose setup does not hold a jar of its classpath as the jar is: one that could not be opened when it was first read, which is otherwise kept for every setup as a jar that holds nothing, or one read again while the setup was built. Every name such a jar declares would be reported as unresolved. The next setup built reads every jar again.
- Return unsuppressed `Error` issues after applying the request's baseline.
- With type resolution, return syntax or compiler errors without running rules. Ignore `SEALED_INHERITOR_IN_DIFFERENT_MODULE`.
- With type resolution, compile with the request's language and API versions, compiler arguments and compiler plugins from the Kotlin compile task covering the file’s sources.
- Read the files of the request's own detekt task as source in every compilation. If content fails to compile alongside the other supplied sources, retry beside the task's own files alone and use that result if it compiles. A caller of a function whose signature changed in a file of its own task keeps its error.
- After compiling a file with type resolution, look at what each of its references resolved to. One that resolved to a library's declaration is a compiled copy that won over a source file when the compiler read it from the class a file read as source compiles its top level to, by the file's package and the name it takes or is given, alone or as one of several files of a class, or when it is a class such a file declares. The tool half then closes the setup, builds one that keeps those classes from its libraries wherever the classpath has them, in a class directory or a jar, and analyzes the file again. No result is told from the setup in which the copy won.
  - A setup is built at most three times for a request. When a copy still wins in the third, or the setup can keep nothing from its libraries, the reply cannot tell and names the copy and the file, and the result is `FAILED` with that note and no findings or compiler errors.
  - The classes found are kept for the setups built after it, by the source file each is a copy of, and are hidden only for a request that reads that file as source. A request that does not read it has the setup built again with the copy back.
  - Looking at the references of a file of 300 lines and about 3,300 references took 40 to 125 ms once the setup was warm, in requests of 1.0 to 2.2 s. The request in which a copy was found took 2.4 s, about 1.2 s more than a warm one, for the second setup and the second analysis. Requests after it pay nothing more.
- Keep in a setup the in-memory file of each source a request was read beside, and use it for a later request only when the source's text equals the text it was made from. A request makes its own file anew, and a file no request names is dropped at that request. The compiler session of a request is still discarded after it, so what a kept file declares is resolved again against what the other files hold. Each of 300 files of 7.7 KB weighed about 210 KB once parsed and one of 2.2 KB about 21 KB, 64 MB and 6 MB for the set, which a setup holds until it is closed: when it has been idle, when no agent session holds it, or when class metadata is released. Warm requests beside those sets took 60 to 300 ms and 170 to 550 ms with the files kept, against 1.3 to 2.6 s and 0.5 to 1.0 s when every file was parsed for every request.
- For a request with `errorsOnly` enabled, check compilation without running rules.
- For a request that asks, say of each name the compiler could not resolve whether a library on the classpath declares it where the file finds a name without a source file declaring it: in the file's package, in a package it imports whole, in a package every Kotlin file imports, or as what an import of that name names. This is read from the jars and class directories themselves and not through the compiler session, which reports every name of a library it lacks as unresolved.
  - A package's names are its class files, what its Kotlin built-ins file declares, and the functions, properties and type aliases of the classes a Kotlin module marker lists for the package, which is where the compiler finds them. The classes of the JDK the worker runs on count as well.
  - An import of all that a library's class holds, and an import of a name inside one, count as declaring the name: what a class gives by such an import is not read. A member the file has through a supertype is not looked for.
  - A setup reads its classpath for this once, when a request first has such a name: 570 ms for 89 jars in a test run, and 27 µs for a package asked about again.

### Compiler plugins

detekt’s own task does not load compiler plugins and runs rules even when compilation fails. The tool half loads compiler plugins so its compiler errors match the compile task’s errors.

- Plugin jars load in a separate class loader alongside detekt’s compiler. Each `CommandLineProcessor` processes its options, then each registered `CompilerPluginRegistrar` registers its extensions for the setup’s analysis session.
- `kotlin.scripting` and `androidx.compose.compiler.plugins.kotlin` are not loaded. Scripting does nothing for a Kotlin source file. Compose does not declare anything needed by source code. Loading it makes calls to composable functions in the file ambiguous with their compiled copies on the classpath. Errors reported only by the Compose plugin, such as a composable call outside a composable function, are not returned.
- Plugins loaded by build tools reference bundled compiler libraries under the compiler’s package, such as `org.jetbrains.kotlin.com.intellij`. If detekt’s compiler uses the library’s original package, the tool half rewrites those references when loading the plugin’s classes.
- A plugin is what one jar of the compile task's plugins lists as its services. It is known by the id its registrar tells, else by the id its option processor tells, else by the name of its jar. A jar that lists no registrar is a library of the plugins and no plugin.
- Plugins target a specific compiler version. A plugin that cannot be made, rejects an option or fails to register is not loaded, and the others are. If a request fails with plugins loaded, the tool half closes the setup and retries with a new setup without plugins. It retains the new setup, in which every plugin is one that is not loaded. If the retry fails, the request fails.
- A plugin that is not loaded is named in the reply with why. The tool half leaves out the errors that the plugin's absence is known to cause, and runs the rules when no others remain. `compiler errors of <plugin>` is then not checked in the file, which an agent is told once for the module.
- What the absence of any other plugin causes is not known: it may declare what the source names. No error is left out for it. The reply says which plugin was not loaded, why, and that the compiler errors it would add or remove are not known.

| Plugin not loaded | Errors left out |
|---|---|
| `org.jetbrains.kotlin.parcelize` | `ABSTRACT_MEMBER_NOT_IMPLEMENTED`, `ABSTRACT_CLASS_MEMBER_NOT_IMPLEMENTED` |
| Any other plugin, a plugin jar that is not there, and plugins Gradle could not resolve | None |

See [shared helpers](../tool-shared/README.md) for compiler state.

## Sync half

`analyzer-detekt/sync` contains `DetektReader`. This [reader](../sync/README.md#readers) runs in the synced build and reports its version, plugins, jars and tasks, including compiler settings for each typed task. See [what the model holds](../sync/README.md#which-detekt-task-answers-for-a-file). `DetektSections` reads the section back into this module's wiring types.

## Limits

- A member whose declaring file the analyzed file does not name at the top level, and that git does not report as changed, is not found as a candidate, as after pulling commits without building. Its unresolved reference is reported as a compiler error of the file. The same holds for a name declared in a file that was not written after its classes, unless the analyzed file imports it by name.
- A resource class is only known to be behind a file written after its jar. After a checkout that keeps older file times, or for a class a sync named no task of, an unresolved resource name is reported as a compiler error of the file.
- A resource declared only in a directory the build generates resources into is not looked for.
- A declaration is read from the file's text a line at a time: one that does not start its line is not seen.
- The compile check for other variants relies on package references in the file. It misses dependencies on the usual variant that do not reference one of its packages, such as a member of a type accessed through another library. It covers only variants built by lint-only tasks. For dependency modules, every variant uses the classes built for the dependency’s usual variant.

See the [worker](../worker/README.md#limits) for limits that type resolution shares with lint.
