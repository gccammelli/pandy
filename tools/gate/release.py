#!/usr/bin/env python3
"""Refuses to release a tag unless everything in it went through the merge gate (tools/gate/README.md).

  release.py TAG    the first job of a tag's build in .github/workflows/build.yml; nothing is built or published if it fails
"""
import re
import sys
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import core  # noqa: E402
import gate  # noqa: E402


def version_of(commit: str) -> tuple:
    text = core.show(commit, gate.VERSION_FILE)
    code, name = re.search(r"(?m)^\s*versionCode = (\d+)$", text), re.search(r'(?m)^\s*versionName = "([0-9.]+)"$', text)
    if not code or not name:
        raise core.Refused("No version in " + gate.VERSION_FILE)
    return int(code.group(1)), name.group(1)


def numbers(name: str) -> list:
    """1.10 is higher than 1.9, and 1.6 the same as 1.6.0."""
    found = [int(n) for n in name.split(".")]
    while found and not found[-1]:
        found.pop()
    return found


def contains(commit: str, earlier: str) -> bool:
    return core.git("merge-base", earlier, commit) == core.git("rev-parse", f"{earlier}^{{commit}}")


def problems(tag: str) -> list:
    """Why [tag] can't be released."""
    commit = core.git("rev-parse", f"refs/tags/{tag}^{{commit}}").decode().strip()
    core.git("fetch", "-q", "origin", "+refs/heads/main:refs/remotes/origin/main")
    last = core.api(f"repos/{gate.REPO}/releases/latest")["tag_name"]
    if last == tag:  # this build is run again after it published
        raise core.Refused(f"{tag} is released already")
    code, name = version_of(commit)
    found = [] if tag == f"v{name}" else [f"the app in {tag} calls itself {name}"]
    last_code, last_name = version_of(f"refs/tags/{last}")
    if code <= last_code:
        found.append(f"versionCode {code} isn't higher than the one in {last}")
    if numbers(name) <= numbers(last_name):
        found.append(f"version {name} isn't higher than {last}")
    if not contains("origin/main", commit):
        found.append(f"{tag} isn't on main")
    if not contains(commit, f"refs/tags/{last}"):
        raise core.Refused("; ".join([*found, f"{tag} doesn't contain the last release, {last}"]))
    return found + core.merge_problems(gate, f"refs/tags/{last}", commit)


def main() -> int:
    try:
        found = problems(sys.argv[1])
    except Exception as e:  # noqa: BLE001 - whatever it is, nothing is released
        found = [str(e) or type(e).__name__]
    print("\n".join(f"::error::{p}" for p in found) or f"Everything in {sys.argv[1]} went through the merge gate.")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
