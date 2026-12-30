#!/usr/bin/env python3
"""Offline regression checks for the build workflow's step that fetches the test libraries."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
STEPS = yaml.safe_load((ROOT / '.github/workflows/build.yml').read_text())['jobs']['android']['steps']
NAMES = [step.get('name') for step in STEPS]


class FetchTest(unittest.TestCase):
    def fetch(self, failures):
        """Runs the step with a gradlew that fails [failures] times. Returns its exit code, what it called and its output."""
        step = STEPS[NAMES.index('Fetch the test libraries')]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            (path / 'gradlew').write_text('''#!/bin/bash
echo "gradlew $*" >> "$LOG"
(( $(grep -c ^gradlew "$LOG") > FAILURES ))
''')
            (path / 'sleep').write_text('''#!/bin/bash
echo "sleep $*" >> "$LOG"
''')
            for name in ('gradlew', 'sleep'):
                (path / name).chmod(0o755)
            env = dict(os.environ, PATH=directory + ':' + os.environ['PATH'], LOG=str(path / 'log'), FAILURES=str(failures))
            # As GitHub runs a step that names no shell.
            result = subprocess.run(['bash', '-e', '-c', step['run']], cwd=directory, env=env, capture_output=True, text=True, timeout=30)
            return result.returncode, (path / 'log').read_text().splitlines(), result.stdout

    def test_it_tries_again_after_longer_and_longer_waits(self):
        fetch, waits = 'gradlew fetchTestLibraries', ['sleep 30', 'sleep 60', 'sleep 120']
        for failures in range(6):
            with self.subTest(failures=failures):
                code, calls, output = self.fetch(failures)
                expected = [fetch]
                for wait in waits[:failures]:
                    expected += [wait, fetch]
                self.assertEqual(calls, expected)
                # Four tries in all: when the last one fails too, so does the step.
                self.assertEqual(code == 0, failures <= 3)
                self.assertEqual(output.count('::warning::'), min(failures, 3))

    def test_a_failure_stops_the_job_before_the_tests(self):
        step = STEPS[NAMES.index('Fetch the test libraries')]
        self.assertLess(NAMES.index('Fetch the test libraries'), NAMES.index('Test'))
        self.assertNotIn('continue-on-error', step)
        self.assertNotIn('if', step)
        self.assertNotIn('shell', step)


if __name__ == '__main__':
    unittest.main()
