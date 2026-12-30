# Build conventions

Convention plugins configure the modules. The root build enables configuration cache and isolated projects. No module publishes artifacts.

| Plugin | Configuration |
|---|---|
| `entangler.kotlin` | JDK 27, JVM 21, warnings as errors, JUnit Jupiter, Truth, `entangler.lint` and a JaCoCo report of the lines the module's tests run |
| `entangler.serialization` | The Kotlin serialization compiler plugin, for a module with `@Serializable` classes, and [`serialization-marks`](../serialization-marks) to compile against |
| `entangler.lint` | Spotless with ktlint for sources under `src` and Kotlin scripts, a 145-character line limit, ktlint rules and the license header, and [detekt](#static-analysis) with its default rules for every source set, run by `check` |
| `entangler.program` | `entangler.kotlin`, the `application` plugin with native access enabled, `worker-client` and Clikt; the module names its main class |
| `entangler.analyzer` | `entangler.kotlin`, `entangler.serialization`, `analyzer-api` and its signature checks for tests |
| `entangler.tool-half` | `entangler.kotlin` for a project nested in an analyzer module: a jar named after both, compiled against that module without packaging it |
| `entangler.sync-half` | `entangler.gradle-logic` for a project nested in an analyzer module: a jar named after both, compiled against `sync` without packaging it, and tested with `sync`'s test fixtures |
| `entangler.gradle-logic` | `entangler.kotlin`, Gradle API, JVM 17, Kotlin API 2.3 and a 95% JaCoCo line-coverage floor enforced by `check` |
| `entangler.benchmarks` | A `benchmarks` source set with kotlinx-benchmark, run as `./gradlew :worker:benchmark` |
| `entangler.root` | Formatting for root scripts, `buildSrc`, `tool-shared` and the version catalog, the license header on the files no module formats, and two JaCoCo line-coverage floors for the whole build enforced by `check`: 97.3% of the lines run by the modules' tests, and 99% with what the [regression suite](../regression/README.md) runs in its own JVM and in the worker it starts |

Spotless enforces the [Apache 2.0](../LICENSE) license header: `spotlessCheck` fails on a covered file without it and `spotlessApply` adds it.

| Files | Header | Placed above |
|---|---|---|
| Kotlin sources and scripts, `sync/*.gradle`, Kotlin under `regression/todo` | [`gradle/license-header-c-style`](../gradle/license-header-c-style) | The first line that is not blank |
| `bin/entangle*`, `bench/*.sh`, the version catalog, `gradle.properties`, `config/detekt.yml`, `regression/todo`'s `gradle.properties` and detekt configuration | [`gradle/license-header-hash-style`](../gradle/license-header-hash-style) | The first line that is not blank, after any `#!` line |

A file keeps the year its header has. The todo app's own Spotless does not ask for the header, so the outer build puts it on that app's files.

## Serializable classes and coverage

The serializer generated for a class makes an instance with a constructor of its own, so the class's declared constructor runs only where code calls it. For a class that is only decoded, JaCoCo would count that constructor's lines as never run.

- A serializable class that nothing constructs with arguments declares its properties in its body, each with its default, so the generated constructor runs their lines. A property only the class reads is `private`.
- Its argument-free constructor carries `@SkippedByGeneratedSerializer`, which JaCoCo leaves out of its reports as it does any annotation whose name holds `Generated`. The annotation goes nowhere else.
- A class that code or a test constructs with arguments, a `data` class, and a class with a property that has no default keep their constructor properties.

```kotlin
@Serializable
private class FileInput @SkippedByGeneratedSerializer constructor() {
    @SerialName("file_path")
    val path: String? = null
}
```

The annotation is kept in class files and is not needed at run time, so modules compile against `serialization-marks` without packaging it.

Run test tasks by name, for example `./gradlew :worker:test :sync:test`. Test JVM options and worker fixture arguments also reach mutation-test JVMs.

Kotlin modules expose an independent `mutate` task, described under [Mutation testing](#mutation-testing). `check` does not run it.

## Mutation testing

`mutate` runs [PIT](https://pitest.org) at the [catalog version](../gradle/libs.versions.toml): it changes a module's compiled main code a little at a time and runs the tests that reach each change. A change no test fails on is a survivor. The task has no threshold, and nothing depends on it.

| Command | Changes | Report |
|---|---|---|
| `./gradlew :sync:mutate` | The module's main classes, with its own tests | `sync/build/reports/pitest` |
| `./gradlew :worker:mutate -Pmutate.classes='com.toasttab.entangler.session.*'` | Only the classes the globs match, separated by commas | `worker/build/reports/pitest` |
| `./gradlew :worker:mutate -Pmutate.of=:analyzer-api` | The main classes of another project, with this module's tests | `worker/build/reports/pitest-analyzer-api` |

- `-Pmutate.threads=<n>` sets how many JVMs run tests at once. The default is half the machine's processors.
- Run one module at a time: each run starts that many JVMs.
- `mutations.xml` in the report directory lists every change with its status, and `index.html` shows them on the source.
- The worker's tests are the ones that run `analyzer-api` and the analyzers, so their own `mutate` reports most of their code as not covered. `-Pmutate.of` measures them with the worker's tests.
- A full run of `worker` takes more than 45 minutes on four threads. Run it a package at a time with `-Pmutate.classes`.
- A fixture built once for a test class, such as a top-level `val`, is built before PIT makes a change and is not built again for it. A change to code that only runs while the fixture is built survives unless a test builds one of its own.

### Accepted survivors

A module keeps the survivors it accepts in `mutation-survivors.tsv` in its directory. A run sets its survivors against that list and prints the rest, so a repeat run shows only what is new or still to be judged.

| Command | Does |
|---|---|
| `./gradlew :sync:mutate` | Prints the survivors that are not on the list, and those on it that are `open`, each as its file and line, class and method, and the change |
| `./gradlew :sync:mutate -Pmutate.strict` | The same, and fails when a survivor is not on the list. An `open` entry does not fail it |
| `./gradlew :sync:mutate -Pmutate.record` | Writes the list from the run. An entry whose change still survives keeps its reason, a new survivor gets `open`, and an entry whose change a test now catches is gone |

- The list is a sorted, tab-separated file with one decision per line, so a decision reads as one line of a diff. A line holds the five things PIT says about a change apart from where it is (class, method, descriptor, mutator, description), then how many such changes survive, then the reason. Position is left out on purpose: editing a file above a change should not make it look like a new one.
- To accept a survivor, record the run and write a reason in place of `open`. To refuse one, write a test that fails on it, or delete the code it shows is dead, and record again.
- More survivors of a change than its entry counts are printed as not on the list.
- A run with `-Pmutate.classes` records those classes and leaves the entries of the others.
- A run with `-Pmutate.of` reads and writes the list of the project whose code it changes. `analyzer-api` and the analyzers keep the list of their run under the worker's tests.
- `./gradlew -p buildSrc test` tests the reading of a report and of a list, the comparison and the recording. `check` does not run it, and nothing tests the task itself.

| Reason | Means |
|---|---|
| `generated: <what>` | The changed code is the Kotlin compiler's output and nothing this repository wrote |
| `unobservable: <why>` | The change makes no difference a test can see, such as a handle left open, a cache not filled or a value that was the same already |
| `environment: <which>` | Only something a unit test does not have shows the difference: a real Gradle build, a real agent, another process |
| `open` | Nobody has judged it. It is a gap in the tests until someone does |

### What the report leaves out

| Left out | How |
|---|---|
| Classes the compiler writes whole: the `$$serializer` of a `@Serializable` class and the `$DefaultImpls` of an interface | `--excludedClasses` |
| Lines that call a logging framework, and code on line 0 of a Kotlin file | PIT's `FLOGCALL` and `FKOTLIN` features, which are on by default |

The report still has changes to code the compiler generates inside a class we wrote, which no test of ours should have to catch:

- The removal of a call to `kotlin.jvm.internal.Intrinsics`, such as the null check after a call into Java. PIT can leave out every line that makes such a call with `--avoidCallsTo`, but a comparison with `==` is one too, and the line's other changes go with it: in `sync` that dropped 88 removed null checks and 90 changes to our own logic, 10 of them survivors.
- The getter of a stored property that no test of the module reads, and the bridge method that calls an interface's default implementation.
- The type check at the start of an inlined `any`, `all` or `none`, and the `Unit` a lambda returns.

## Static analysis

detekt analyzes each source set of every Kotlin module with the classpath it compiles against. It runs the rules detekt has on by default at the catalog's version, with the changes [`config/detekt.yml`](../config/detekt.yml) makes to them, and the `entangler` rule set in [`build-rules`](../build-rules). `buildSrc` is not analyzed.

| Command | Runs |
|---|---|
| `./gradlew detekt` | Every module's analysis, without tests |
| `./gradlew :worker:detektMain` | One source set of one module |
| `./gradlew :build-rules:test` | The tests of the rules in [`build-rules`](../build-rules) |

Reports are under each module's `build/reports/detekt`.

### Rules turned on or set up here

| Rule | Enforces |
|---|---|
| `BracesOnIfStatements` | An `if` with an `else` has braces on every branch when it spans lines, and none when it is on one line |
| `UndocumentedPublicClass`, `UndocumentedPublicFunction`, `UndocumentedPublicProperty` | KDoc on public classes, functions and properties in main sources. A constructor property named in its class's KDoc as `[name]` or `@property name` is documented. A companion object without a name needs none |
| `OutdatedDocumentation` | A `@param` or `@property` names a parameter or a constructor property the declaration has, in the declaration's order. Not every parameter needs one. A property declared in the class's body has its KDoc on itself |
| `KDocReferencesNonPublicProperty`, `DeprecatedBlockTag` | KDoc of a public class names no private property, and has no `@deprecated` tag where the annotation belongs |
| `ForbiddenImport` | Tests use JUnit Jupiter and Truth: no `org.junit.Test`, `org.junit.Assert`, `kotlin.test`, AssertJ or Hamcrest |
| `ForbiddenMethodCall/sleep` | No `Thread.sleep` and no kotlinx `delay` in test sources |
| `ForbiddenMethodCall/clock` | No `Instant.now()`, `System.currentTimeMillis()` or `System.nanoTime()` in main sources: the time comes from a clock the class is given |
| `ForbiddenComment` | No issue, ticket or pull request reference in a comment, such as `#1234`, `JIRA-123` or `PR 12`. A comment with `TODO` may have one |
| `ExpressionBodySyntax`, `EqualsOnSignatureLine`, `OptionalUnit` | A function that only returns an expression has an expression body, with `=` on the line of its signature and no `Unit` return type written out |
| `CascadingCallWrapping`, `MandatoryBracesLoops`, `CollapsibleIfStatements` | A chain that wraps wraps at every call, a loop has braces, and an `if` that holds only another `if` is one `if` |
| `RedundantExplicitType`, `UnnecessaryParentheses`, `UnnecessaryBackticks`, `UnnecessaryFullyQualifiedName`, `UnnecessaryInnerClass` | Nothing is written that changes nothing. Parentheses that make precedence plain may stay |
| `ElseCaseInsteadOfExhaustiveWhen`, `UnnecessaryNotNullCheck`, `NullCheckOnMutableProperty`, `CastNullableToNonNullableType`, `UnconditionalJumpStatementInLoop`, `MissingPackageDeclaration` | Potential bugs detekt leaves off by default. `CastNullableToNonNullableType` is for main sources |
| `DontDowncastCollectionTypes`, `UnnecessaryLet`, `UnnecessaryAny`, `UseIfEmptyOrIfBlank` | Uses of the standard library detekt leaves off by default |
| `NoBracelessIf` | An `if` without an `else` has its body in braces |
| `NoCamelCaseTestName` | A JUnit test's name is a sentence in backticks |
| `NoRawJson` | In main sources, a kotlinx.serialization JSON tree is carried and not picked apart or built by hand, as [below](#json-trees) |
| `NoByteArrayInDataClass` | No `ByteArray` parameter in a data class's constructor |
| `NoCompanionInTest` | No companion object in test sources, unless it holds a `@JvmStatic` declaration |
| `NoEmDash` | No em dash, U+2014, in a comment, KDoc or string literal |
| `NoDefaultOnInjected` | No default value on a function-typed parameter of a constructor in main sources |

`NoBracelessIf` and the six rules after it are the `entangler` rule set. The others are detekt's own. A rule detekt leaves tests out of by default leaves out all four test source sets here.

### Rules turned off here

| Rule | Why |
|---|---|
| `LongMethod`, `LargeClass`, `CyclomaticComplexMethod`, `TooManyFunctions`, `LongParameterList`, `NestedBlockDepth`, `ComplexCondition`, `ReturnCount`, `ThrowsCount`, `LoopWithTooManyJumpStatements`, `MagicNumber` | Thresholds of size and complexity, which no rule here sets |
| `MaxLineLength`, `ModifierOrder`, `NewLineAtEndOfFile`, `WildcardImport` | Spotless enforces them with ktlint |
| `MatchingDeclarationName` | ktlint's `filename` rule names a file, and allows one named for what its declarations share |
| `StringShouldBeRawString` | Expected output in tests is written with `\n` and `\"`, a line of the output to a line of the test |
| `TooGenericExceptionCaught` | The worker and the tool halves run other tools' code and have to survive whatever it throws |
| `MemberNameEqualsClassName` | A class is named for what it holds, as `Sessions` holds `sessions` |
| `SpreadOperator` | A list passed to a `vararg` has to be spread |
| `UnreachableCode` | The compiler reports it, and warnings are errors. detekt's own report is wrong after a call it cannot resolve, as [below](#what-detekt-does-not-see) |
| `ImplicitDefaultLocale` | It reports every `format`, and only one with a decimal conversion such as `%.1f` depends on the locale. Those are given `Locale.ROOT` |
| `InvalidPackageDeclaration` | A stand-in for another plugin's class declares that class's package |
| `AbstractClassCanBeInterface`, `AbstractClassCanBeConcreteClass`, `SerialVersionUIDInSerializableClass`, `FunctionOnlyReturningConstant` | Each reported only stand-ins and fixtures that have the shape of the class they stand for |

Of the rules detekt has off by default that were tried, these stay off, since each reported only code that is right:

| Rule | What it reported |
|---|---|
| `MaxChainedCallsOnSameLine` | A chain of six short calls that fits the line, and a call that fits the line stays on it |
| `MissingUseCall` | A closeable that a pool or a field keeps open on purpose, and a reader of a string |
| `ExitOutsideMain` | The worker ending its own process when it stalls, idles or is told to stop |
| `PropertyUsedBeforeDeclaration` | Properties wired in a circle, each read by a lambda of the other |
| `RedundantVisibilityModifier` | A fixture whose modifiers are what its test reads |

A rule that earns only marks is turned off, and its marks go with it.

### Permitted uses

A rule has no allowlist of files and no module has a baseline: the build reads none, and a `detekt-baseline-<source set>.xml` beside a build script changes nothing. A use that is what the code is for is marked where it is.

| Mechanism | Where | Use it for |
|---|---|---|
| `@Suppress("<rule>")` | The narrowest declaration that holds the use: a function, a property or a constructor parameter, a class when most of it is that use, and `@file:Suppress` only for a file that is nothing else | The one function that reads the clock, the one test helper that sleeps, a declaration that reads into JSON whose shape this repository does not own |
| `includes` or `excludes` of whole source sets | The rule in `config/detekt.yml` | A rule for test sources alone, or for main sources alone |

- Test sources are `src/test`, `src/testFixtures`, `src/regressionTest` and `src/benchmarks`.
- A rule that is configured more than once is suppressed by its whole id: `@Suppress("ForbiddenMethodCall/clock")` or `@Suppress("ForbiddenMethodCall/sleep")`. detekt does not honor `ForbiddenMethodCall` alone for either.
- Tests wait for another thread or process with `await` from `harness-api`'s test fixtures, which is the one helper that sleeps.

### JSON trees

`NoRawJson` is about the tree types of kotlinx.serialization: `JsonElement`, `JsonObject`, `JsonArray`, `JsonPrimitive` and `JsonNull`.

| | What | Examples |
|---|---|---|
| Not reported | Carrying a tree | A tree type as the type of a parameter, a property, a return value or a type argument. A tree passed along. `decodeFromJsonElement` and `encodeToJsonElement`, and a helper such as `decode(serializer, input)`. `JsonNull` or an empty `JsonObject(emptyMap())` as the default of a parameter or a property |
| Reported | Reading into a tree | `jsonObject`, `jsonArray`, `jsonPrimitive`, `jsonNull`, `contentOrNull`, `int`, `boolean` and the other readers. `is`, `as`, `as?` and a `when` branch against a tree type. `parseToJsonElement`. An index into, a `for` over, or `keys`, `get`, `content` and the like on a name the file declares a tree |
| Reported | Building a tree by hand | `JsonObject(...)`, `JsonArray(...)`, `JsonPrimitive(...)`, `JsonNull` as a value, `buildJsonObject`, `buildJsonArray` and their `put` and `add` |

- In place of reading, decode the tree into a `@Serializable` class and read that. In place of building, encode a class.
- A mark is for code that has to read JSON whose shape this repository does not own, such as another tool's settings file.
- The rule resolves no types. It does not see a member read from a tree whose type is inferred or declared in another file, from the implicit receiver, or from a call's result.
- Test sources are not checked: a test asserts on JSON a program printed.

### What detekt does not see

detekt at this version analyzes without a module's compiler plugins. In a module that uses the Kotlin serialization plugin, a call to a generated `serializer()` is an unresolved reference to it, and its task prints that compiler errors were found during analysis. A rule that asks the compiler about such an expression gets no answer, or a wrong one: detekt takes the code after `decode(Told.serializer(), it) ?: return null` to be unreachable. `UnreachableCode` is off for that reason. No other rule reported anything false in those modules when the rules were turned on. When one does, fix nothing and mark nothing: turn the rule off here and say so in the table above.
