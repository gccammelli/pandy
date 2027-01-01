"""What a change to Pandy must prove, that the phone test would notice a wrong slice, and that a release refuses what skipped the gate."""
import hashlib
import io
import re
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
WORKFLOWS = ROOT / ".github/workflows"
sys.dont_write_bytecode = True
sys.path.insert(0, str(HERE))
import core  # noqa: E402
import evidence  # noqa: E402
import gate  # noqa: E402
import on_phone  # noqa: E402
import release  # noqa: E402
import test_core  # noqa: E402

VERSION = '        versionCode = 6\n        versionName = "1.0.5"\n        minSdk = 26\n'
BUMP = VERSION.replace("= 6", "= 7").replace("1.0.5", "1.0.6")
NOTES = "fastlane/metadata/android/en-US/changelogs/7.txt"


class RequirementsTest(unittest.TestCase):
    commit = test_core.RepositoryTest.commit

    def setUp(self):
        test_core.RepositoryTest.setUp(self)
        self.base = self.commit({gate.VERSION_FILE: VERSION, "shared/src/commonMain/kotlin/A.kt": "1", "tools/gate/on_phone.py": "x = 1\n"})

    def need(self, files):
        need = gate.requirements(self.base, self.commit(files))
        self.base = core.git("rev-parse", "HEAD").decode().strip()
        self.assertEqual(["android", "coverage"], need["checks"])
        return need["phone"], need["reviews"]

    def test_the_app_needs_both_engines_on_a_phone(self):
        for path in ("shared/src/commonMain/kotlin/A.kt", "app/src/main/B.kt", "app/src/debug/C.kt", "gradle/libs.versions.toml", "iosApp/iosApp/D.swift", "something.new", "tools/new.py"):
            self.assertEqual((["bambu", "orca"], True), self.need({path: "2"}), path)

    def test_docs_tests_and_workflows_need_reviews_only(self):
        for path in ("README.md", "docs/images/a.png", ".github/workflows/build.yml", "tools/gate/gate.py", "shared/src/commonTest/kotlin/T.kt", "shared/src/androidUnitTest/kotlin/T.kt", "app/src/test/T.kt", NOTES):
            self.assertEqual(([], True), self.need({path: "2"}), path)

    def test_a_version_bump_needs_neither(self):
        self.assertEqual(([], False), self.need({gate.VERSION_FILE: BUMP, NOTES: "- New"}))
        self.assertEqual((["bambu", "orca"], True), self.need({gate.VERSION_FILE: BUMP.replace("26", "21")}))
        self.assertEqual(([], True), self.need({gate.VERSION_FILE: VERSION.replace("26", "21"), "README.md": "3"}))
        self.assertEqual((["bambu", "orca"], True), self.need({gate.VERSION_FILE: BUMP.replace("26", "21"), "app/src/main/B.kt": "3"}))

    def test_the_record_stays_good_exactly_until_the_app_changes(self):
        def app():
            return gate.app_digest(core.git("rev-parse", "HEAD").decode().strip())

        before = app()
        self.need({"README.md": "4", "tools/gate/x.py": "1", gate.VERSION_FILE: BUMP})
        self.assertEqual(before, app())
        self.need({"app/src/main/B.kt": "4"})
        self.assertNotEqual(before, app())


def phone(engine, **change):
    runs = [{"check": c, "passed": True, "problems": [], "gcode_sha256": "1"} for c in sorted(gate.PHONE_CHECKS[engine])]
    return {"kind": "phone", "commit": test_core.OLD, "app": "app", "engine": engine, "made_by": "m", "engine_version": "1.2", "addon_version": "0.1", "addon_sha256": "a", "apk_sha256": "b", "runs": runs, **change}


class PhoneRecordTest(unittest.TestCase):
    NEED = {**test_core.NEED, "phone": ["bambu", "orca"], "app": "app", "made_by": "m"}

    def judge(self, *records, need=None):
        return test_core.judge([*test_core.GOOD, *records], need or self.NEED, rules=gate)

    def test_both_engines_pass(self):
        self.assertEqual([], self.judge(phone("bambu"), phone("orca")))
        self.assertEqual([], self.judge(need={**self.NEED, "phone": []}))

    def test_a_missing_or_outdated_record_refuses(self):
        self.assertEqual(2, len(self.judge()))
        for engine, other in (("bambu", "orca"), ("orca", "bambu")):
            self.assertEqual(1, len(self.judge(phone(other))))
            self.assertEqual(1, len(self.judge(phone(other), phone(engine, app="older"))), "the app changed since")
            for change in ({"made_by": "older"}, {"made_by": None}, {"engine_version": ""}, {"addon_version": None}, {"addon_sha256": ""}, {"addon_sha256": "c"}, {"apk_sha256": "c"}):
                with self.subTest(engine, change=change):
                    self.assertTrue(self.judge(phone(other), phone(engine, **change)))
        self.assertEqual(2, len(self.judge(phone("bambu", made_by=None), phone("orca", made_by=None), need={**self.NEED, "made_by": None})), "a commit without the script")

    def test_every_check_must_be_there_and_pass(self):
        for engine, other in (("bambu", "orca"), ("orca", "bambu")):
            for i in range(len(gate.PHONE_CHECKS[engine])):
                for change in (None, {"passed": False}, {"passed": "yes"}, {"problems": ["x"]}, {"problems": None}, {"gcode_sha256": None}):
                    runs = phone(engine)["runs"]
                    runs[i:i + 1] = [{**runs[i], **change}] if change else []
                    with self.subTest(engine, i=i, change=change):
                        self.assertEqual(1, len(self.judge(phone(other), phone(engine, runs=runs))))

    def test_a_later_failure_outweighs_an_earlier_pass(self):
        failed = phone("orca", runs=[{**r, "passed": False} for r in phone("orca")["runs"]])
        self.assertEqual(2, len(self.judge(phone("bambu"), phone("orca"), failed)))
        self.assertEqual([], self.judge(phone("bambu"), failed, phone("orca")))


class SlicedTest(unittest.TestCase):
    """on_phone.problems() on G-code made up here."""
    GOOD = ("; HEADER_BLOCK_START\n; generated by OrcaSlicer 1.2 on 2026-01-01\n; HEADER_BLOCK_END\nM190 S55\nG28\nG29\n; CHANGE_LAYER\nM620 S0A\nM620 S1A\n; FEATURE: Prime tower\n" + "; FEATURE: Outer wall\n" * 60 +
            "M140 S0\n; curr_bed_type = Textured PEI Plate\n; filament_type = PLA;PLA\n; nozzle_temperature = 220,220\n; printer_model = Bambu Lab P1S\n; nozzle_diameter = 0.4\n")

    def problems(self, gcode=GOOD, engine="orca", version="1.2", boxes=2, md5=None):
        out = io.BytesIO()
        with zipfile.ZipFile(out, "w") as z:
            z.writestr("Metadata/plate_1.gcode", gcode)
            z.writestr("Metadata/plate_1.gcode.md5", md5 or hashlib.md5(gcode.encode()).hexdigest().upper())
        return on_phone.problems(out.getvalue(), engine, version, boxes)

    def test_a_right_slice_passes(self):
        self.assertEqual([], self.problems())

    def test_everything_else_is_noticed(self):
        for old, new in (("Slicer 1.2", "Slicer 1.1"), ("generated by OrcaSlicer", "BambuStudio"), ("PLA;PLA", "PLA;PETG"), ("220,220", "220,400"), ("220,220", "220"), ("P1S", "X1 Carbon"), ("G28\n", ""), ("M190 S55", "M190 S35"), ("M190 S55\n", ""), ("Textured PEI", "Cool"),
                         ("diameter = 0.4", "diameter = 0.6"), ("M620 S1A\n", ""), ("; FEATURE: Prime tower\n", ""), ("; FEATURE: Outer wall\n" * 60, "")):
            with self.subTest(old, new=new):
                self.assertIn(old, self.GOOD)
                self.assertEqual(1, len(self.problems(self.GOOD.replace(old, new))))
        self.assertEqual(1, len(self.problems(md5="0" * 32)))
        self.assertEqual(1, len(self.problems(engine="bambu")), "the other engine's file")
        bambu = self.GOOD.replace("; generated by OrcaSlicer 1.2 on 2026-01-01", "; BambuStudio 1.2")
        self.assertEqual([], self.problems(bambu, engine="bambu"))
        self.assertEqual(1, len(self.problems(bambu)))
        self.assertEqual(1, len(self.problems(version="")))
        self.assertEqual(1, len(on_phone.problems(b"", "orca", "1.2", 1)))


class PhoneTest(unittest.TestCase):
    def results(self, swapped=None, result=None, there=b"device"):
        """on_phone.results() with a phone that answers from here; after [swapped] checks someone changes the add-on on it."""
        done, removed = [], []
        app = hashlib.sha256(b"apk").hexdigest()

        def installed(_, package):
            return app if package == on_phone.APP else "other" if swapped is not None and len(done) > swapped else "addon"

        def once(_, engine, check):
            done.append((engine, check))
            return result or {"ok": True, "engine_version": "1.2"}, b"file"

        def adb(_, *command, **__):
            removed.extend(c for c in command if command[0] == "uninstall")
            return mock.Mock(stdout=there + b"\n", returncode=0)

        with tempfile.TemporaryDirectory() as tmp:
            Path(tmp, "app.apk").write_bytes(b"apk")
            with mock.patch.multiple(on_phone, APK=Path(tmp, "app.apk"), must=lambda *_: None, slice_once=once, problems=lambda *_: []), \
                    mock.patch.multiple(on_phone.Phone, installed=installed, version=lambda *_: "0.1", adb=adb), mock.patch("builtins.print"):
                found = []
                try:
                    for record in on_phone.results("serial", Path(tmp)):
                        found.append(record)
                except SystemExit:
                    pass
        return found, removed

    def test_it_records_what_the_gate_accepts(self):
        found, removed = self.results()
        self.assertEqual([], [p for engine, r in found for p in gate.phone_problems({**r, "made_by": "m"}, engine, "m")])
        self.assertEqual(["bambu", "orca"], [engine for engine, _ in found])
        self.assertEqual(["uninstall", on_phone.APP], removed)

    def test_another_app_on_the_phone_leaves_no_record(self):
        for swapped, records in ((0, 0), (2, 0), (4, 1)):
            found, removed = self.results(swapped=swapped)
            self.assertEqual((records, ["uninstall", on_phone.APP]), (len(found), removed))

    def test_a_failure_is_recorded_as_one(self):
        for result in ({"ok": False, "text": "no"}, {"ok": "yes", "engine_version": "1.2"}, {}):
            found, _ = self.results(result=result or {"text": None})
            for engine, r in found:
                self.assertTrue(gate.phone_problems({**r, "made_by": "m"}, engine, "m"))

    def test_the_command_posts_what_the_gate_accepts(self):
        for spoiled in (False, True):
            posted, found = [], [(e, {k: v for k, v in phone(e, addon_sha256="" if spoiled else "a").items() if k not in ("kind", "commit", "app", "engine", "made_by")}) for e in gate.ENGINES]
            with tempfile.TemporaryDirectory() as tmp, mock.patch.multiple(evidence.reviewing, STATE=Path(tmp), checkout_of=lambda _: test_core.PR, clean_head=lambda: test_core.HEAD,
                                                                          post=lambda _, record, *__: posted.append(record)), \
                    mock.patch.object(gate, "app_digest", return_value="app"), mock.patch.object(on_phone, "results", return_value=found):
                if spoiled:
                    with self.assertRaises(SystemExit):
                        evidence.phone(mock.Mock(number=5, serial="s"))
                else:
                    evidence.phone(mock.Mock(number=5, serial="s"))
            made_by = core.maker(gate, "phone", lambda path: (ROOT / path).read_text())
            problems = test_core.judge([*test_core.GOOD, *posted], {**PhoneRecordTest.NEED, "made_by": made_by}, rules=gate)
            self.assertEqual((2, spoiled), (len(posted), bool(problems)))

    def test_without_the_phone_nothing_is_touched(self):
        self.assertEqual(([], []), self.results(there=b"offline"))

    def test_the_two_halves_fit(self):
        screen = (ROOT / "app/src/debug/java/io/github/gccammelli/pandy/SlicingTestActivity.kt").read_text()
        self.assertEqual({c for checks in gate.PHONE_CHECKS.values() for c in checks}, set(re.findall(r'(?m)^ +"(\w+)" -> ', screen)))
        self.assertIn(f'"{on_phone.PRINTER} 0.4 nozzle"', screen)
        self.assertIn("Repo.demo || !Repo.state.value.on", screen, "it must not run where a printer is saved")
        self.assertIn('android:name=".SlicingTestActivity"', (ROOT / "app/src/debug/AndroidManifest.xml").read_text())
        self.assertIn(on_phone.APP.removeprefix("io.github.gccammelli.pandy"), (ROOT / gate.VERSION_FILE).read_text())


class ReleaseTest(unittest.TestCase):
    commit = test_core.RepositoryTest.commit

    def setUp(self):
        test_core.RepositoryTest.setUp(self)
        self.commit({gate.VERSION_FILE: VERSION})
        core.git("tag", "v1.0.5")
        self.commit({gate.VERSION_FILE: BUMP})
        core.git("tag", "v1.0.6")

    def problems(self, tag="v1.0.6", last="v1.0.5", main=None, merges=()):
        core.git("update-ref", "refs/remotes/origin/main", main or "HEAD")
        real = core.git
        with mock.patch.multiple(core, api=lambda _: {"tag_name": last}, git=lambda *a: b"" if a[0] == "fetch" else real(*a), merge_problems=lambda *_: list(merges)):
            return release.problems(tag)

    def test_a_release_whose_merges_passed(self):
        self.assertEqual([], self.problems())

    def test_a_merge_that_skipped_the_gate_stops_it(self):
        self.assertEqual(["#7 merged without passing merge-gate"], self.problems(merges=["#7 merged without passing merge-gate"]))
        for outcome, code in (([], 0), (["x"], 1), (core.Refused("x"), 1), (KeyError("x"), 1), (SyntaxError("x"), 1)):
            with mock.patch.object(release, "problems", **({"side_effect": outcome} if isinstance(outcome, Exception) else {"return_value": outcome})), mock.patch.object(sys, "argv", ["release.py", "v1"]), mock.patch("builtins.print"):
                self.assertEqual(code, release.main())

    def test_the_tag_must_be_the_apps_new_version_on_main(self):
        self.assertEqual(1, len(self.problems(main="v1.0.5")), "not on main")
        core.git("tag", "v1.0.7")
        self.assertEqual(1, len(self.problems("v1.0.7")), "the app calls itself 1.0.6")
        self.commit({gate.VERSION_FILE: BUMP.replace("1.0.6", "1.0.8")})
        core.git("tag", "v1.0.8")
        self.assertEqual(1, len(self.problems("v1.0.8", "v1.0.6")), "versionCode wasn't raised")
        self.commit({gate.VERSION_FILE: BUMP.replace("1.0.6", "1.0.4").replace("= 7", "= 8")})
        core.git("tag", "v1.0.4")
        self.assertEqual(["version 1.0.4 isn't higher than v1.0.6"], self.problems("v1.0.4", "v1.0.6"))
        self.assertTrue(release.numbers("1.10") > release.numbers("1.9.3") > release.numbers("1.9") == release.numbers("1.9.0"))
        for tag, last in (("v1.0.6", "v1.0.6"), ("v1.0.5", "v1.0.6"), ("v9", "v1.0.5")):
            with self.subTest(tag), self.assertRaises(core.Refused):
                self.problems(tag, last)

    def test_nothing_is_built_or_published_before_the_check(self):
        text = (WORKFLOWS / "build.yml").read_text()
        jobs = dict(re.findall(r"(?ms)^  ([\w-]+):\n(.*?)(?=^  [\w-]+:\n|\Z)", text.split("\njobs:\n")[1]))
        self.assertIn('run: python3 -I tools/gate/release.py "$GITHUB_REF_NAME"', jobs["merged-through-the-gate"])
        self.assertNotIn("continue-on-error", jobs["merged-through-the-gate"])
        for name, needs in (("android", "needs: merged-through-the-gate"), ("ios", "needs: merged-through-the-gate"), ("release", "needs: [merged-through-the-gate, android, ios]")):
            self.assertIn(needs, jobs[name])
            self.assertIn("needs.merged-through-the-gate.result == 'success'", jobs[name])
        self.assertIn("if: ${{ !cancelled() && needs.android.result == 'success' }}", jobs["coverage"], "or it is skipped with the check for tags, on every pull request")
        self.assertEqual(["release"], [name for name, job in jobs.items() if "contents: write" in job])
        self.assertEqual(["android"], [name for name, job in jobs.items() if "KEYSTORE" in job])


class GateTest(unittest.TestCase):
    def test_the_workflow_makes_the_checks_the_gate_asks_for(self):
        text = (WORKFLOWS / "build.yml").read_text()
        for name in gate.CI_CHECKS:
            self.assertRegex(text, rf"(?m)^  {name}:$")


class AutoMergeTest(unittest.TestCase):
    """auto-merge.yml merges by itself, so it must have no way round a required merge-gate."""

    def test_it_merges_with_the_workflows_own_rights_after_the_required_checks(self):
        text = (WORKFLOWS / "auto-merge.yml").read_text()
        self.assertIn("GH_TOKEN: ${{ github.token }}", text)
        self.assertNotIn("secrets.", text, "another token could be one that the rules make an exception for")
        self.assertNotRegex(text, r"--admin|/merge\b|statuses: write|checks: write")
        self.assertLess(text.index('gh pr checks "$number" --required'), text.index('gh pr merge "$number" --squash --match-head-commit "$head_sha"'))
        self.assertEqual(1, text.count("gh pr merge"))

    def test_no_other_workflow_can_post_the_verdict(self):
        for path in WORKFLOWS.glob("*.yml"):
            if path.name != "merge-gate.yml":
                self.assertNotRegex(path.read_text(), r"statuses: write|write-all", path.name)


if __name__ == "__main__":
    unittest.main()
