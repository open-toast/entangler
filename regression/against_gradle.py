"""What entangler says of a module's files, next to what the repository's own Gradle tasks say of them.

usage: regression/against_gradle.py

Writes the scratch file into its module with a problem for detekt, one for detekt with type resolution and one for lint, runs
the module's tasks for those three through Gradle, and reads the reports they write. Holds when, for the scratch file and for
every other Kotlin file of the module's main sources, each analyzer of the worker reports the same rules at the same places as
the task that runs that analyzer, and when the scratch file's three problems are among them. The build's lint also checks test
sources, so the same holds for lint on a second scratch file among the module's tests. Then holds when the worker's format
command leaves an unformatted scratch file as the module's Spotless task leaves it.

Gradle is run only here, to be compared with: the worker never runs it to answer. Builds the to-do app first, which needs an Android
SDK, and takes as long as those Gradle tasks do.
"""
import glob
import os
import subprocess
import sys
import xml.etree.ElementTree as ElementTree

import scratch

# The Gradle task that runs each analyzer on the module's main sources, and where under the module it writes its report.
TASKS = {
    "detekt": ("detekt", "build/reports/detekt/detekt.xml"),
    "detekt-tr": ("detektDebug", "build/reports/detekt/debug.xml"),
    "lint": ("lintDebug", "build/reports/lint-results-debug.xml"),
}
LINT_ERRORS = ("Error", "Fatal")
MODULE_DIRECTORY = scratch.SOURCE_DIRECTORY.split("/src/")[0]
BUILD_SCRIPT = "build.gradle.kts"
TEST_NAME = scratch.NAME + "Test"
TEST_RELATIVE = scratch.RELATIVE.replace("/src/main/", "/src/test/").replace(scratch.NAME, TEST_NAME)


def gradle(worktree, tasks):
    """Runs the module's tasks, all of them even when one fails, as a task that finds a problem does. Returns what Gradle printed."""
    command = ["./gradlew", "--continue", "--console=plain", "-q"] + ["%s:%s" % (scratch.MODULE, task) for task in tasks]
    return subprocess.run(command, cwd=worktree, capture_output=True, text=True).stdout[-4000:]


def detekt_report(path, worktree):
    """The errors in a detekt report, as (rule, line, column) by file relative to the worktree."""
    found = {}
    for file in ElementTree.parse(path).getroot().iter("file"):
        name = os.path.relpath(os.path.join(worktree, file.get("name")), worktree)
        for error in file.iter("error"):
            if error.get("severity") == "error":
                found.setdefault(name, set()).add((error.get("source").split(".")[-1], int(error.get("line")), int(error.get("column"))))
    return found


def lint_report(path, worktree):
    """The errors in a lint report, as (rule, line, column) by file relative to the worktree. Lint names files from the module."""
    found = {}
    for issue in ElementTree.parse(path).getroot().iter("issue"):
        location = issue.find("location")
        if issue.get("severity") in LINT_ERRORS and location is not None:
            name = os.path.relpath(os.path.join(worktree, MODULE_DIRECTORY, location.get("file")), worktree)
            found.setdefault(name, set()).add((issue.get("id"), int(location.get("line", 0)), int(location.get("column", 0))))
    return found


def checked(output):
    """What `check` printed: for each file, each analyzer's outcome and its findings as (rule, line, column)."""
    files = {}
    for line in output.splitlines():
        if line.startswith("    "):
            place, rule = line.split()[:2]
            row, column = place.split(":")
            findings.add((rule.rstrip(":"), int(row), int(column)))
        elif line.startswith("  "):
            findings = set()
            analyzers[line.split()[0]] = (line.split()[1], findings)
        elif line:
            analyzers = files.setdefault(line, {})
    return files


def main():
    if len(sys.argv) != 1:
        sys.exit(__doc__)
    worktree = os.path.realpath(scratch.prepare())
    path = os.path.join(worktree, scratch.RELATIVE)
    test_path = os.path.join(worktree, TEST_RELATIVE)
    subprocess.run([scratch.LAUNCHER, "start"], check=True)
    scratch.refuse_changed(worktree)
    checks = scratch.Checks()
    main_sources = os.path.join(worktree, MODULE_DIRECTORY, "src", "main")
    try:
        with open(path, "w") as file:
            file.write(scratch.TYPED_PROBLEMS)
        os.makedirs(os.path.dirname(test_path), exist_ok=True)
        with open(test_path, "w") as file:
            file.write(scratch.PROBLEMS.replace(scratch.NAME, TEST_NAME))
        sources = sorted(glob.glob(os.path.join(main_sources, "**", "*.kt"), recursive=True))
        written = {analyzer: os.path.join(worktree, MODULE_DIRECTORY, report) for analyzer, (_, report) in TASKS.items()}
        for report in written.values():
            if os.path.exists(report):
                os.remove(report)
        printed = gradle(worktree, [task for task, _ in TASKS.values()])
        reports = {}
        for analyzer, report in written.items():
            if checks.expect(os.path.exists(report), "Gradle's %s wrote its report" % TASKS[analyzer][0], printed):
                reports[analyzer] = (lint_report if analyzer == "lint" else detekt_report)(report, worktree)
        script = os.path.join(worktree, MODULE_DIRECTORY, BUILD_SCRIPT)
        said = checked(scratch.launcher("check", *sources, test_path, script))
        for analyzer, by_file in reports.items():
            task = TASKS[analyzer][0]
            differing = {}
            for source in sources:
                relative = os.path.relpath(source, worktree)
                outcome, findings = said.get(relative, {}).get(analyzer, ("missing", set()))
                if outcome != "OK" or findings != by_file.get(relative, set()):
                    differing[relative] = "the worker: %s %s, Gradle: %s" % (outcome, sorted(findings), sorted(by_file.get(relative, set())))
            checks.expect(not differing, "%s reports what Gradle's %s does in each of the module's %d files" % (analyzer, task, len(sources)), "\n".join("%s: %s" % pair for pair in differing.items()))
        relative = os.path.relpath(script, worktree)
        outcome, findings = said.get(relative, {}).get("lint", ("missing", set()))
        expected = reports.get("lint", {}).get(relative, set())
        checks.expect(outcome == "OK" and findings == expected, "lint reports what Gradle's %s does in the module's build script" % TASKS["lint"][0], "the worker: %s %s, Gradle: %s" % (outcome, sorted(findings), sorted(expected)))
        planted = {"detekt": scratch.DETEKT_RULE, "detekt-tr": scratch.TYPED_RULE, "lint": scratch.LINT_RULE}
        for analyzer, rule in planted.items():
            both = [rule in {finding[0] for finding in findings} for findings in (reports.get(analyzer, {}).get(scratch.RELATIVE, set()), said.get(scratch.RELATIVE, {}).get(analyzer, ("", set()))[1])]
            checks.expect(all(both), "and both report %s in the scratch file" % rule, both)
        both = [scratch.LINT_RULE in {finding[0] for finding in findings} for findings in (reports.get("lint", {}).get(TEST_RELATIVE, set()), said.get(TEST_RELATIVE, {}).get("lint", ("", set()))[1])]
        checks.expect(all(both), "and both report %s in the scratch file among the tests" % scratch.LINT_RULE, both)
        os.remove(test_path)

        with open(path, "w") as file:
            file.write(scratch.UNFORMATTED)
        scratch.launcher("format", path)
        formatted = open(path).read()
        with open(path, "w") as file:
            file.write(scratch.UNFORMATTED)
        printed = gradle(worktree, [scratch.FORMAT_TASK])
        checks.expect(open(path).read() == formatted != scratch.UNFORMATTED, "the format command leaves an unformatted file as Gradle's %s does" % scratch.FORMAT_TASK, printed)
    finally:
        for written in (path, test_path):
            if os.path.exists(written):
                os.remove(written)
    checks.finish()


main()
