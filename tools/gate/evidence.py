#!/usr/bin/env python3
"""Runs the checks a pull request needs and posts what they gave, for the merge gate to judge (tools/gate/README.md).

  evidence.py status PR                             what the gate would say now
  evidence.py review PR [--model M] [--answers F]   ask the reviewers; F answers their earlier findings
  evidence.py phone  PR --serial SERIAL             build the test app, install it, slice with both engines through the add-on
  evidence.py same                                  whether the shared files are the same in all three repositories

Run it in a clean checkout of the pull request's newest commit. For someone else's, run main's copy on it
(tools/gate/README.md): its own copy would run with your account before anything is checked. The phone test prints nothing and contacts no printer.
"""
import json
import sys
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import gate  # noqa: E402
import on_phone  # noqa: E402
import reviewing  # noqa: E402


def phone(args):
    tested = reviewing.new_record("phone", reviewing.checkout_of(args.number))
    keep, all_passed = reviewing.folder(tested, "phone"), True
    for engine, found in on_phone.results(args.serial, keep):
        record = dict(tested, engine=engine, **found)
        (keep / f"{engine}.json").write_text(json.dumps(record, indent=1))
        problems = gate.phone_problems(record, engine, record["made_by"])
        all_passed &= not problems
        reviewing.post(args.number, record, f"Phone test, {gate.ENGINES[engine]} {record['engine_version']}: {'passed' if not problems else 'failed'}",
                       [f"- {r['check']}: {'passed' if r['passed'] else 'FAILED: ' + reviewing.line(r['problems'][0])}" for r in record["runs"]] + [f"- {p}" for p in problems])
    if not all_passed:
        raise SystemExit(1)


if __name__ == "__main__":
    reviewing.main(__doc__, {"phone": phone}, lambda made: made["phone"].add_argument("--serial", required=True))
