"""What the regression tests share: the worker's socket, the scratch source file they write and what the project's rules say of it."""
import json
import os
import re
import socket
import subprocess
import sys

HOME = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SOCKET = os.path.join(HOME, "var", "run", "worker.sock")
LAUNCHER = os.path.join(HOME, "bin", "entangle")
EVENTS = os.path.join(HOME, "var", "log", "events.jsonl")

# The scratch file goes into a module every worktree of the project can analyze with types, and comes out again at the end.
SOURCE_DIRECTORY = "feature/domain/src/main/java/com/example/feature"
MODULE = ":feature:domain"
PACKAGE = "com.example.feature"
NAME = "EntanglerRegression"
RELATIVE = "%s/%s.kt" % (SOURCE_DIRECTORY, NAME)

# A class with no KDoc that reads the clock: detekt wants the KDoc and lint forbids the call.
PROBLEMS = "package %s\n\nclass %s {\n    fun now(): Long = System.currentTimeMillis()\n}\n" % (PACKAGE, NAME)
DETEKT_RULE = "UndocumentedPublicClass"
LINT_RULE = "ForbiddenClockCall"
# The same class with a call that cannot be on null, which only detekt with type resolution can tell.
TYPED_PROBLEMS = PROBLEMS.replace("}\n", "\n    fun length(text: String): Int = text?.length ?: 0\n}\n")
TYPED_RULE = "UnnecessarySafeCall"
CLEAN = (
    "package %s\n\nimport com.example.app.api.InstantSource\nimport javax.inject.Inject\n\n/**\n * Supplies timestamps.\n */\n"
    "class %s @Inject constructor(private val instantSource: InstantSource) {\n"
    "    /**\n     * Returns the current time in milliseconds since the Unix epoch.\n     */\n"
    "    fun now(): Long = instantSource.millis()\n}\n"
) % (PACKAGE, NAME)
UNFORMATTED = CLEAN.replace("fun now(): Long = instantSource.millis()", "fun now( ) : Long   =  instantSource.millis()")
# The same class as a merge leaves it when both sides changed the function: nothing an analyzer says of it holds.
CONFLICTED = PROBLEMS.replace("    fun now", "<<<<<<< HEAD\n    fun now").replace("}\n", "=======\n    fun now(): Long = 0\n>>>>>>> other\n}\n")
CHECK_TASKS = ("spotlessCheck", "detekt")
# The analyzers that check a Kotlin file of that module.
ANALYZERS = ("lint", "detekt-tr", "detekt", "spotless")
FORMAT_TASK = "spotlessApply"


def ask(request):
    with socket.socket(socket.AF_UNIX) as connection:
        connection.connect(SOCKET)
        connection.sendall(request.encode())
        connection.shutdown(socket.SHUT_WR)
        with connection.makefile("rb") as reply:
            return reply.read().decode()


def launcher(*words):
    return subprocess.run([LAUNCHER, *words], capture_output=True, text=True).stdout


def named(text):
    """The launcher commands a piece of advice names, in the order it names them."""
    return re.findall(re.escape(LAUNCHER) + r" ([a-z-]+)", text)


def printed(output):
    """What `check` printed for one file: each analyzer's line, and the rules listed under it, both by analyzer."""
    lines, rules = {}, {}
    for line in output.splitlines()[1:]:
        if line.startswith("    "):
            rules[analyzer].append(line.split()[1].rstrip(":"))
        elif line.startswith("  "):
            analyzer = line.split()[0]
            lines[analyzer] = line
            rules[analyzer] = []
    return lines, rules


def require_worker_telling():
    """Starts the worker when it is not running and stops the test unless the worker tells agents what it finds."""
    subprocess.run([LAUNCHER, "start"], check=True)
    mode = launcher("mode").strip()
    if "ON" not in mode.upper():
        sys.exit("the worker's mode is %r: run `bin/entangle mode on` first" % mode)


def main_checkout(worktree):
    common = subprocess.run(["git", "-C", worktree, "rev-parse", "--path-format=absolute", "--git-common-dir"], capture_output=True, text=True, check=True)
    return os.path.dirname(common.stdout.strip())


def refuse_changed(worktree):
    """The scratch file must be the only change, so that the branch in the answers is the scratch file alone."""
    changed = subprocess.run(["git", "-C", worktree, "status", "--porcelain"], capture_output=True, text=True, check=True).stdout.strip()
    if changed:
        sys.exit("%s has changes of its own. Use a worktree with none:\n%s" % (worktree, changed[:400]))
    if os.path.exists(os.path.join(worktree, RELATIVE)):
        sys.exit("%s exists already" % RELATIVE)


def events_of(session):
    rows = []
    with open(EVENTS) as log:
        for line in log:
            if session in line:
                try:
                    rows.append(json.loads(line))
                except ValueError:
                    pass
    return rows


class Checks:
    """Counts what held and what did not, and says so line by line."""

    def __init__(self):
        self.failed = 0

    def expect(self, held, what, detail=""):
        print("%s  %s" % ("ok  " if held else "FAIL", what))
        if not held:
            self.failed += 1
            for line in str(detail).rstrip().split("\n")[:12]:
                print("        " + line[:200])
        return held

    def finish(self):
        print("%s" % ("all held" if not self.failed else "%d did not hold" % self.failed))
        sys.exit(1 if self.failed else 0)

