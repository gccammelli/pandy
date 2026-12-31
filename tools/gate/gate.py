#!/usr/bin/env python3
"""Decides whether a pull request may merge, from evidence on GitHub alone. Anything missing or unreadable refuses.

  gate.py PR_NUMBER    run by .github/workflows/merge-gate.yml from main, never from the pull request's own copy

The rules are in tools/gate/README.md. This file holds what is Pandy's own; core.py is shared with the two slicer repositories.
"""
import sys
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import core  # noqa: E402
from core import *  # noqa: E402,F403  the tools and the tests use the shared functions from here

REPO = "gccammelli/pandy"
SUBJECT = "Pandy, a phone app for Bambu Lab printers that slices with Bambu Studio and OrcaSlicer through its slicer add-on"
OTHER_MODELS = ()
# Machine-written files: reviewers get the names, not megabytes of values. The record lists them.
GENERATED = ("shared/src/*Test/resources/*.json",)
# Nothing here reaches the Android app. Every path that isn't listed counts as part of it, iosApp/ too: no test covers that one.
NOT_IN_APP = ("docs/*", "*.md", "LICENSE", ".gitignore", ".coderabbit.yaml", ".codecov.yml", ".github/*", "fastlane/metadata/*", "tools/gate/*",
              "tools/android-smoke.py", "tools/android-smoke.sh", "tools/check_codecov.py", "tools/sequence_fixtures.py",
              "app/src/test/*", "shared/src/commonTest/*", "shared/src/androidUnitTest/*")
VERSION_FILE = "app/build.gradle.kts"
VERSION_LINES = (r"(?m)^(\s*versionCode = )\d+$", r'(?m)^(\s*versionName = )"[0-9.]+"$')
BESIDE_VERSION = ("fastlane/metadata/android/*/changelogs/*.txt",)
CI_CHECKS = ("android", "coverage")
ENGINES = {"bambu": "BambuStudio", "orca": "OrcaSlicer"}
# What each engine must have done on a phone through the app's own code; on_phone.py says what each one is.
PHONE_CHECKS = {"bambu": {"plate", "filaments", "project"}, "orca": {"plate", "filaments"}}
# The code that decides what is in a record: one made by another version of it doesn't count. The app's half of the test
# (app/src/debug) is part of the tested app.
MAKERS = {"phone": ("tools/gate/on_phone.py",)}


def app_digest(commit: str) -> str:
    return core.digest(core.app_files(sys.modules[__name__], commit))


def requirements(base: str, head: str) -> dict:
    """What a change from [base] to [head] has to prove."""
    _, app, bump = core.changes(sys.modules[__name__], base, head)
    there = core.tree(head).keys() >= set(MAKERS["phone"])
    return {"checks": list(CI_CHECKS), "reviews": not bump, "phone": sorted(ENGINES) if app else [], "app": app_digest(head),
            "made_by": core.maker(sys.modules[__name__], "phone", lambda path: core.show(head, path)) if there else None}


def phone_problems(record, engine: str, made_by) -> list:
    if not record:
        return [f"no phone test with {ENGINES[engine]} for this version of the app"]
    problems = []
    if not made_by or record.get("made_by") != made_by:
        problems.append(f"the phone test with {ENGINES[engine]} was made by another version of {MAKERS['phone'][0]}")
    if not all(isinstance(record.get(k), str) and record[k] for k in ("engine_version", "addon_version", "addon_sha256", "apk_sha256")):
        problems.append(f"the phone test with {ENGINES[engine]} doesn't say which app and add-on it used")
    runs = {r.get("check"): r for r in record.get("runs") or []}
    for check in sorted(PHONE_CHECKS[engine]):
        run = runs.get(check)
        if not run:
            problems.append(f"the phone test with {ENGINES[engine]} lacks {check}")
        elif run.get("passed") is not True or run.get("problems") != [] or not run.get("gcode_sha256"):
            problems.append(f"{check} failed on the phone with {ENGINES[engine]}")
    return problems


def engine_problems(_pr: dict, need: dict, found: list) -> list:
    phones = core.latest([r for r in found if r["app"] == need["app"]], "phone", "engine")
    problems = [p for engine in need["phone"] for p in phone_problems(phones.get(engine), engine, need["made_by"])]
    # Two halves of different builds don't show that one app does both.
    if len({(phones[e].get("apk_sha256"), phones[e].get("addon_sha256")) for e in need["phone"] if e in phones}) > 1:
        problems.append("the engines weren't tested with the same app and add-on")
    return problems


if __name__ == "__main__":
    sys.exit(core.main(sys.modules[__name__]))
