"""Gives every stream its own Gradle user home, with one read-only copy of the dependency cache shared between them.

usage: homes.py --project <project.json> [--from ~/.gradle]

Builds that run side by side out of one Gradle user home take turns on its locks, so five sessions at once mostly wait. Each
stream's `gradle_home` is created with links to the wrapper distributions, toolchains, init scripts and build-scan settings of the home named by
--from, and a copy of its `gradle.properties`. The project's `dependency_cache` gets a copy of that home's downloaded modules
without lock files, which Gradle reads through `GRADLE_RO_DEP_CACHE` as its documentation describes for a shared read-only
cache. Run it once, while no build is using the home it copies from. Delete the directories when the evals are over.
"""
import argparse
import os
import shutil
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from run import Project  # noqa: E402

LINKED = ("wrapper", "jdks", "init.d", "develocity")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--project", required=True)
    parser.add_argument("--from", dest="source", default="~/.gradle")
    arguments = parser.parse_args()
    project = Project(arguments.project)
    source = os.path.realpath(os.path.expanduser(arguments.source))
    cache = project.path(project.settings["dependency_cache"])
    os.makedirs(cache, exist_ok=True)
    modules = next(name for name in sorted(os.listdir(os.path.join(source, "caches")), reverse=True) if name.startswith("modules-"))
    copied = subprocess.run(
        ["rsync", "-a", "--exclude", "*.lock", "--exclude", "gc.properties", os.path.join(source, "caches", modules), cache],
        capture_output=True, text=True,
    )
    if copied.returncode != 0:
        sys.exit("could not copy the dependency cache: " + copied.stderr[-500:])
    for stream in project.streams.values():
        if "gradle_home" not in stream:
            continue
        home = project.path(stream["gradle_home"])
        os.makedirs(home, exist_ok=True)
        for name in LINKED:
            if os.path.exists(os.path.join(source, name)) and not os.path.lexists(os.path.join(home, name)):
                os.symlink(os.path.join(source, name), os.path.join(home, name))
        properties = os.path.join(source, "gradle.properties")
        if os.path.exists(properties):
            shutil.copyfile(properties, os.path.join(home, "gradle.properties"))
        print(home)
    print(cache)


if __name__ == "__main__":
    main()
