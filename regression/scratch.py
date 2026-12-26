"""What the regression tests share: the worker's socket, the to-do app they run against, the scratch file they write there and what its rules say of it."""
import hashlib
import json
import os
import re
import shutil
import socket
import subprocess
import sys

HOME = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SOCKET = os.path.join(HOME, "var", "run", "worker.sock")
LAUNCHER = os.path.join(HOME, "bin", "entangle")
EVENTS = os.path.join(HOME, "var", "log", "events.jsonl")

# The to-do app, the repository made from it, and that repository's second worktree, which is the one the tests work in.
FIXTURE = os.path.join(HOME, "regression", "todo")
CHECKOUTS = os.path.join(HOME, "var", "regression")
MAIN = os.path.join(CHECKOUTS, "todo")
WORKTREE = os.path.join(CHECKOUTS, "todo-work")
# What the worktree has to have built for the analyzers that resolve types: the module's classes and its lint model.
BUILT = (":app:compileDebugKotlin", ":app:lintDebug")

SOURCE_DIRECTORY = "app/src/main/kotlin/com/example/todo"
MODULE = ":app"
PACKAGE = "com.example.todo"
NAME = "EntanglerRegression"
RELATIVE = "%s/%s.kt" % (SOURCE_DIRECTORY, NAME)

# A class with no KDoc that calls what the app's oldest Android does not have: detekt wants the KDoc and lint forbids the call.
PROBLEMS = "package %s\n\nclass %s {\n    fun now(): Long = java.time.Instant.now().toEpochMilli()\n}\n" % (PACKAGE, NAME)
DETEKT_RULE = "UndocumentedPublicClass"
LINT_RULE = "NewApi"
# The same class with a call that cannot be on null, which only detekt with type resolution can tell.
TYPED_PROBLEMS = PROBLEMS.replace("}\n", "\n    fun length(text: String): Int = text?.length ?: 0\n}\n")
TYPED_RULE = "UnnecessarySafeCall"
CLEAN = (
    "package %s\n\n/** Supplies timestamps. */\nclass %s {\n"
    "    /** The current time in milliseconds since the Unix epoch. */\n"
    "    fun now(): Long = System.currentTimeMillis()\n}\n"
) % (PACKAGE, NAME)
UNFORMATTED = CLEAN.replace("fun now(): Long = System.currentTimeMillis()", "fun now( ) : Long   =  System.currentTimeMillis()")
# The same class as a merge leaves it when both sides changed the function: nothing an analyzer says of it holds.
CONFLICTED = PROBLEMS.replace("    fun now", "<<<<<<< HEAD\n    fun now").replace("}\n", "=======\n    fun now(): Long = 0\n>>>>>>> other\n}\n")
CHECK_TASKS = ("spotlessCheck", "detekt")
# The analyzers that check a Kotlin file of that module.
ANALYZERS = ("lint", "detekt-tr", "detekt", "spotless")
FORMAT_TASK = "spotlessApply"


def git(directory, *words):
    identity = ["-c", "user.name=entangler", "-c", "user.email=entangler@example.com"]
    return subprocess.run(["git", "-C", directory, *identity, *words], capture_output=True, text=True, check=True).stdout


def fixture_hash():
    digest = hashlib.sha256()
    for directory, _, names in sorted(os.walk(FIXTURE)):
        for name in sorted(names):
            path = os.path.join(directory, name)
            digest.update(os.path.relpath(path, FIXTURE).encode())
            with open(path, "rb") as file:
                digest.update(file.read())
    return digest.hexdigest()


def prepare():
    """Makes a repository of the to-do app with a second worktree, builds that worktree, and syncs it. Returns the worktree."""
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or os.path.expanduser("~/Library/Android/sdk")
    if not os.path.isdir(sdk):
        sys.exit("the to-do app is an Android app: set ANDROID_HOME to an Android SDK")
    stamp = os.path.join(CHECKOUTS, "fixture.sha256")
    wanted = fixture_hash()
    if not os.path.exists(stamp) or open(stamp).read() != wanted:
        shutil.rmtree(CHECKOUTS, ignore_errors=True)
        shutil.copytree(FIXTURE, MAIN, ignore=shutil.ignore_patterns("build", ".gradle", ".kotlin", "local.properties"))
        git(MAIN, "init", "--quiet", "--initial-branch", "main")
        git(MAIN, "add", "--all")
        git(MAIN, "commit", "--quiet", "--message", "The to-do app")
        git(MAIN, "update-ref", "refs/remotes/origin/main", "HEAD")
        git(MAIN, "symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
        git(MAIN, "worktree", "add", "--quiet", "-b", "regression", WORKTREE)
        with open(stamp, "w") as file:
            file.write(wanted)
    for checkout in (MAIN, WORKTREE):
        with open(os.path.join(checkout, "local.properties"), "w") as file:
            file.write("sdk.dir=%s\n" % sdk)
    built = subprocess.run(["./gradlew", "--console=plain", "-q", *BUILT], cwd=WORKTREE, capture_output=True, text=True)
    if built.returncode != 0:
        sys.exit("the to-do app did not build:\n%s" % (built.stdout + built.stderr)[-2000:])
    subprocess.run([LAUNCHER, "sync", WORKTREE], check=True, capture_output=True)
    return WORKTREE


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

