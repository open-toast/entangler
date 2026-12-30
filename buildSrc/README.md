# Build conventions

The root build enables configuration cache and isolated projects. No module publishes artifacts.

| Plugin | Configuration |
|---|---|
| `entangler.kotlin` | JDK 27, JVM 21, warnings as errors, JUnit Jupiter, Truth, `entangler.lint` and a JaCoCo line-coverage report for the module's tests |
| `entangler.serialization` | The Kotlin serialization compiler plugin, for modules with `@Serializable` classes, and a compile-only dependency on [`serialization-marks`](../serialization-marks) |
| `entangler.lint` | Spotless with ktlint for sources under `src` and Kotlin scripts, a 145-character line limit, ktlint rules and the license header, and [detekt](#static-analysis) with its default rules for every source set, run by `check` |
| `entangler.program` | `entangler.kotlin`, the `application` plugin with native access enabled, `worker-client` and Clikt; the module names its main class |
| `entangler.analyzer` | `entangler.kotlin`, `entangler.serialization`, `analyzer-api` and its signature checks for tests |
| `entangler.tool-half` | `entangler.kotlin` for a project nested in an analyzer module: a jar named after both, compiled against that module without packaging it |
| `entangler.sync-half` | `entangler.gradle-logic` for a project nested in an analyzer module: a jar named after both, compiled against `sync` without packaging it, and tested with `sync`'s test fixtures |
| `entangler.gradle-logic` | `entangler.kotlin`, Gradle API, JVM 17, Kotlin API 2.3 and a 95% JaCoCo line-coverage floor enforced by `check` |
| `entangler.java-agent` | `entangler.kotlin`, JVM 17, ASM, a jar that carries its runtime classpath, and the location of this build's Gradle distribution for tests; the module names its `Premain-Class` |
| `entangler.benchmarks` | A `benchmarks` source set with kotlinx-benchmark, run as `./gradlew :worker:benchmark` |
| `entangler.root` | Formatting for root scripts, `buildSrc`, `tool-shared` and the version catalog, the license header on the files no module formats, and two JaCoCo line-coverage floors for the whole build enforced by `check`: 99.5% of the lines run by the modules' tests, and 99.5% with what the [regression suite](../regression/README.md) runs in its own JVM and in the worker it starts |

Spotless enforces the [Apache 2.0](../LICENSE) license header: `spotlessCheck` fails on a covered file without it and `spotlessApply` adds it.

| Files | Header | Placed above |
|---|---|---|
| Kotlin sources and scripts, `sync/*.gradle`, Kotlin under `regression/todo` | [`gradle/license-header-c-style`](../gradle/license-header-c-style) | The first line that is not blank |
| `bin/entangle*`, `bench/*.sh`, the version catalog, `gradle.properties`, `config/detekt.yml`, `regression/todo`'s `gradle.properties` and detekt configuration | [`gradle/license-header-hash-style`](../gradle/license-header-hash-style) | The first line that is not blank, after any `#!` line |

Each file keeps its existing header year. The todo app's own Spotless does not require the header, so the outer build adds it to that app's files.

## Serializable classes and coverage

A generated serializer creates instances through a generated constructor. The class's declared constructor runs only when code calls it, so JaCoCo reports its lines as uncovered if the class is only decoded.

- If no code constructs a serializable class with arguments, declare its properties with defaults in the class body so the generated constructor runs those lines. Make properties `private` if only the class reads them.
- Annotate its no-argument constructor with `@SkippedByGeneratedSerializer`. JaCoCo excludes declarations with this annotation, as it does for any annotation with `Generated` in its name. Use the annotation only on these constructors.
- Keep constructor properties in classes that code or tests construct with arguments, `data` classes, and classes with properties that have no default.

```kotlin
@Serializable
private class FileInput @SkippedByGeneratedSerializer constructor() {
    @SerialName("file_path")
    val path: String? = null
}
```

The annotation is kept in class files and is not needed at run time, so modules compile against `serialization-marks` without packaging it.

Run test tasks by name, for example `./gradlew :worker:test :sync:test`. Test JVM options and worker fixture arguments also reach mutation-test JVMs.

## Mutation testing

`mutate` runs [PIT](https://pitest.org) at the [catalog version](../gradle/libs.versions.toml): it mutates a module's compiled main code and runs the tests that cover each mutation. A mutation survives if no test fails. The task has no threshold, and nothing depends on it.

| Command | Changes | Report |
|---|---|---|
| `./gradlew :sync:mutate` | The module's main classes, with its own tests | `sync/build/reports/pitest` |
| `./gradlew :worker:mutate -Pmutate.classes='com.toasttab.entangler.session.*'` | Only classes matching the comma-separated globs | `worker/build/reports/pitest` |
| `./gradlew :worker:mutate -Pmutate.of=:analyzer-api` | The main classes of another project, with this module's tests | `worker/build/reports/pitest-analyzer-api` |

- `-Pmutate.threads=<n>` sets how many JVMs run tests at once. The default is half the machine's processors.
- Run one module at a time: each run starts that many JVMs.
- `mutations.xml` in the report directory lists every change with its status, and `index.html` shows them on the source.
- The worker's tests exercise `analyzer-api` and the analyzers. Those modules' own `mutate` tasks therefore report most of their code as uncovered. `-Pmutate.of` measures them with the worker's tests.
- A full run of `worker` takes more than 45 minutes on four threads. Run it a package at a time with `-Pmutate.classes`.
- PIT builds fixtures shared by a test class, such as a top-level `val`, before mutating code and does not rebuild them for each mutation. Mutations in fixture setup code survive unless a test builds its own fixture.

### Accepted survivors

A module records accepted survivors in `mutation-survivors.tsv` in its directory. Each run compares its survivors with that list and prints new survivors and entries awaiting a decision.

| Command | Does |
|---|---|
| `./gradlew :sync:mutate` | Prints unlisted survivors and entries marked `open`, including the file, line, class, method and mutation |
| `./gradlew :sync:mutate -Pmutate.strict` | The same, and fails when a survivor is not on the list. An `open` entry does not fail it |
| `./gradlew :sync:mutate -Pmutate.record` | Updates the list from the run. Existing survivors keep their reasons, new survivors get `open`, and mutations now caught by tests are removed |

- The list is a sorted, tab-separated file with one decision per line: class, method, descriptor, mutator, description, survivor count and reason. Position is omitted so edits above a change do not make it look new.
- To accept a survivor, record the run and write a reason in place of `open`. To reject one, write a test that catches the mutation or delete the dead code it reveals, then record again.
- If a mutation has more survivors than its recorded count, the run reports the excess as unlisted.
- A run with `-Pmutate.classes` records those classes and preserves entries for the others.
- A run with `-Pmutate.of` reads and writes the list in the project being mutated. `analyzer-api` and the analyzers record survivors from runs using the worker's tests.
- `./gradlew -p buildSrc test` tests report parsing, list parsing, comparison and recording. `check` does not run it, and nothing tests the task itself.

| Reason | Means |
|---|---|
| `generated: <what>` | The Kotlin compiler generated the mutated code |
| `unobservable: <why>` | Tests cannot observe the change, such as a handle left open, a cache not populated or a value already equal to its replacement |
| `environment: <which>` | Observing the change requires a real Gradle build, a real agent or another process unavailable to a unit test |
| `open` | Not yet reviewed; treat it as a test gap until reviewed |

### What the report leaves out

| Left out | How |
|---|---|
| Entirely compiler-generated classes: the `$$serializer` of a `@Serializable` class and the `$DefaultImpls` of an interface | `--excludedClasses` |
| Lines that call a logging framework, and code on line 0 of a Kotlin file | PIT's `FLOGCALL` and `FKOTLIN` features, which are on by default |

The report still includes mutations in compiler-generated code inside handwritten classes. Tests should not need to catch these mutations:

- The removal of a call to `kotlin.jvm.internal.Intrinsics`, such as the null check after a call into Java. `--avoidCallsTo` excludes every line containing such a call, including calls generated for `==` comparisons. It also excludes other mutations on those lines. In `sync`, this removed 88 null-check mutations and 90 mutations in handwritten logic, including 10 survivors.
- The getter of a stored property that no test of the module reads, and the bridge method that calls an interface's default implementation.
- The type check at the start of an inlined `any`, `all` or `none`, and the `Unit` a lambda returns.

## Static analysis

detekt analyzes each source set of every Kotlin module with the classpath it compiles against. It runs the default rules for the catalog's detekt version, modified by [`config/detekt.yml`](../config/detekt.yml), plus the `entangler` rule set in [`build-rules`](../build-rules). `buildSrc` is not analyzed.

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
| `UndocumentedPublicClass`, `UndocumentedPublicFunction`, `UndocumentedPublicProperty` | KDoc on public classes, functions and properties in main sources. A constructor property named in its class's KDoc as `[name]` or `@property name` is documented. Unnamed companion objects do not need KDoc |
| `OutdatedDocumentation` | Each `@param` or `@property` tag must name an existing parameter or constructor property, in declaration order. Tags are optional. Document properties declared in the class body directly on those properties |
| `KDocReferencesNonPublicProperty`, `DeprecatedBlockTag` | KDoc of a public class names no private property, and has no `@deprecated` tag where the annotation belongs |
| `ForbiddenImport` | Tests use JUnit Jupiter and Truth: no `org.junit.Test`, `org.junit.Assert`, `kotlin.test`, AssertJ or Hamcrest |
| `ForbiddenMethodCall/sleep` | No `Thread.sleep` and no kotlinx `delay` in test sources |
| `ForbiddenMethodCall/clock` | No `Instant.now()`, `System.currentTimeMillis()` or `System.nanoTime()` in main sources: classes receive a clock as a dependency |
| `ForbiddenComment` | No issue, ticket or pull request reference in a comment, such as `#1234`, `JIRA-123` or `PR 12`. A comment with `TODO` may have one |
| `ExpressionBodySyntax`, `EqualsOnSignatureLine`, `OptionalUnit` | A function that only returns an expression has an expression body, with `=` on the line of its signature and no `Unit` return type written out |
| `CascadingCallWrapping`, `MandatoryBracesLoops`, `CollapsibleIfStatements` | Wrap every call in a multiline chain, use braces for loops, and merge nested `if` statements into one `if` when the outer body contains only the inner `if` |
| `RedundantExplicitType`, `UnnecessaryParentheses`, `UnnecessaryBackticks`, `UnnecessaryFullyQualifiedName`, `UnnecessaryInnerClass` | No redundant syntax. Parentheses that clarify precedence may stay |
| `ExitOutsideMain` | Only a `main` function may end the process, using the exit status returned by the code it runs |
| `ElseCaseInsteadOfExhaustiveWhen`, `UnnecessaryNotNullCheck`, `NullCheckOnMutableProperty`, `CastNullableToNonNullableType`, `UnconditionalJumpStatementInLoop`, `MissingPackageDeclaration` | Potential bugs detekt leaves off by default. `CastNullableToNonNullableType` is for main sources |
| `DontDowncastCollectionTypes`, `UnnecessaryLet`, `UnnecessaryAny`, `UseIfEmptyOrIfBlank` | Uses of the standard library detekt leaves off by default |
| `NoBracelessIf` | An `if` without an `else` has its body in braces |
| `NoCamelCaseTestName` | A JUnit test's name is a sentence in backticks |
| `NoRawJson` | In main sources, pass kotlinx.serialization JSON trees without inspecting or manually building them, as [below](#json-trees) |
| `NoByteArrayInDataClass` | No `ByteArray` parameter in a data class's constructor |
| `NoCompanionInTest` | No companion object in test sources, unless it holds a `@JvmStatic` declaration |
| `NoEmDash` | No em dash, U+2014, in a comment, KDoc or string literal |
| `NoDefaultOnInjected` | No default value on a function-typed parameter of a constructor in main sources |

`NoBracelessIf` and the six rules after it are the `entangler` rule set. The others are detekt's own. Rules that exclude tests by default exclude all four test source sets here.

### Rules turned off here

| Rule | Why |
|---|---|
| `LongMethod`, `LargeClass`, `CyclomaticComplexMethod`, `TooManyFunctions`, `LongParameterList`, `NestedBlockDepth`, `ComplexCondition`, `ReturnCount`, `ThrowsCount`, `LoopWithTooManyJumpStatements`, `MagicNumber` | No rules here impose size or complexity thresholds |
| `MaxLineLength`, `ModifierOrder`, `NewLineAtEndOfFile`, `WildcardImport` | Spotless enforces them with ktlint |
| `MatchingDeclarationName` | ktlint's `filename` rule enforces file naming and allows names based on the declarations' shared purpose |
| `StringShouldBeRawString` | Expected output in tests is written with `\n` and `\"`, with one output line per test line |
| `TooGenericExceptionCaught` | The worker and the tool halves run other tools' code and have to survive whatever it throws |
| `MemberNameEqualsClassName` | A class is named for what it holds, as `Sessions` holds `sessions` |
| `SpreadOperator` | A list passed to a `vararg` has to be spread |
| `UnreachableCode` | The compiler reports it, and warnings are errors. detekt's own report is wrong after a call it cannot resolve, as [below](#what-detekt-does-not-see) |
| `ImplicitDefaultLocale` | It reports every `format`, and only one with a decimal conversion such as `%.1f` depends on the locale. Those calls use `Locale.ROOT` |
| `InvalidPackageDeclaration` | A stand-in for another plugin's class declares that class's package |
| `AbstractClassCanBeInterface`, `AbstractClassCanBeConcreteClass`, `SerialVersionUIDInSerializableClass`, `FunctionOnlyReturningConstant` | These reported only stand-ins and fixtures that must match the classes they represent |

These rules remain off because they reported only valid code:

| Rule | What it reported |
|---|---|
| `MaxChainedCallsOnSameLine` | A chain of six short calls that fits on one line. Calls that fit stay on one line |
| `MissingUseCall` | A closeable intentionally kept open by a pool or field, and a string reader |
| `PropertyUsedBeforeDeclaration` | Circular property dependencies, where each property's lambda reads the other property |
| `RedundantVisibilityModifier` | A fixture with modifiers inspected by its test |

If every finding for a rule needs a suppression, turn off the rule and remove its suppressions.

### Permitted uses

Rules have no file allowlists, and modules have no baselines. The build does not read baselines, so adding a `detekt-baseline-<source set>.xml` beside a build script has no effect. When the reported use is the code's purpose, mark its declaration.

| Mechanism | Where | Use it for |
|---|---|---|
| `@Suppress("<rule>")` | The narrowest declaration containing the use: a function, property or constructor parameter. Use a class-level suppression only when most of the class needs it, and `@file:Suppress` only when the entire file does | A function that reads the clock, a test helper that sleeps, or a declaration that inspects JSON with a schema this repository does not control |
| `includes` or `excludes` of whole source sets | The rule in `config/detekt.yml` | A rule for test sources alone, or for main sources alone |

- Test sources are `src/test`, `src/testFixtures`, `src/regressionTest` and `src/benchmarks`.
- A rule that is configured more than once is suppressed by its whole id: `@Suppress("ForbiddenMethodCall/clock")` or `@Suppress("ForbiddenMethodCall/sleep")`. detekt does not honor `ForbiddenMethodCall` alone for either.
- Tests wait for another thread or process with `await` from `harness-api`'s test fixtures, the only helper that sleeps.

### JSON trees

`NoRawJson` is about the tree types of kotlinx.serialization: `JsonElement`, `JsonObject`, `JsonArray`, `JsonPrimitive` and `JsonNull`.

| | What | Examples |
|---|---|---|
| Not reported | Carrying a tree | A tree type as the type of a parameter, a property, a return value or a type argument. A tree passed along. `decodeFromJsonElement` and `encodeToJsonElement`, and a helper such as `decode(serializer, input)`. `JsonNull` or an empty `JsonObject(emptyMap())` as the default of a parameter or a property |
| Reported | Reading into a tree | `jsonObject`, `jsonArray`, `jsonPrimitive`, `jsonNull`, `contentOrNull`, `int`, `boolean` and the other readers. `is`, `as`, `as?` and a `when` branch against a tree type. `parseToJsonElement`. An index into, a `for` over, or `keys`, `get`, `content` and the like on a variable or property declared as a tree in the file |
| Reported | Building a tree by hand | `JsonObject(...)`, `JsonArray(...)`, `JsonPrimitive(...)`, `JsonNull` as a value, `buildJsonObject`, `buildJsonArray` and their `put` and `add` |

- To read JSON, decode the tree into a `@Serializable` class and read its properties. To build JSON, encode a class.
- Use a suppression when code must inspect JSON with a schema this repository does not control, such as another tool's settings file.
- The rule does not resolve types. It does not see a member read from a tree whose type is inferred or declared in another file, from the implicit receiver, or from a call's result.
- Test sources are not checked: a test asserts on JSON a program printed.

### What detekt does not see

detekt at this version analyzes without a module's compiler plugins. In a module that uses the Kotlin serialization plugin, detekt cannot resolve a call to a generated `serializer()`, and its task prints that compiler errors were found during analysis. Rules that query the compiler about these expressions receive missing or incorrect results. For example, detekt treats the code after `decode(Told.serializer(), it) ?: return null` as unreachable. `UnreachableCode` is off for that reason. No other rule reported anything false in those modules when the rules were turned on. If one does, leave the code unchanged: turn the rule off here and record it in the table above.
