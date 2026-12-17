"""scripts/rc/redeploy-shared-stack.sh: the Postgres backup step (RC-OPS-TESTS-4).

The backup runs before the stop step and is owner-only from its first byte; a failed dump leaves no file and ends the
run. `docker` is a fake on PATH, and the run dir is a temporary one, so nothing real is changed (the
preflight only probes local ports read-only).
"""
from __future__ import annotations

import os
import pathlib
import re
import shutil
import stat
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[3]
STACK = ROOT / "scripts" / "rc" / "redeploy-shared-stack.sh"

FAKE_DOCKER = """#!/bin/sh
case "$*" in
  *pg_dumpall*) [ -n "$FAKE_DUMP_FAIL" ] && { echo partial; exit 3; }; echo "-- dump";;
  *) exit 0;;
esac
"""


@unittest.skipUnless(shutil.which("bash") and shutil.which("gzip"), "needs bash and gzip")
class BackupStepTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        base = pathlib.Path(self.dir.name)
        self.bin, self.run_dir = base / "bin", base / "run"
        self.bin.mkdir()
        self.run_dir.mkdir()
        docker = self.bin / "docker"
        docker.write_text(FAKE_DOCKER)
        docker.chmod(0o755)

    def tearDown(self):
        self.dir.cleanup()

    def run_stack(self, *args, **env):
        return subprocess.run(["bash", str(STACK), "--checkout", str(ROOT), *args], capture_output=True, text=True,
                              timeout=120, env=dict(os.environ, PATH=f"{self.bin}:{os.environ['PATH']}",
                                                    NIVAS_RUN_DIR=str(self.run_dir), **env))

    def backups(self):
        return sorted((self.run_dir / "backups").glob("*")) if (self.run_dir / "backups").exists() else []

    def test_the_backup_is_owner_only_from_the_start(self):
        old = os.umask(0o022)  # a permissive caller umask must not leak into the dump file
        try:
            p = self.run_stack("--only", "backup")
        finally:
            os.umask(old)
        self.assertEqual(p.returncode, 0, p.stdout + p.stderr)
        files = self.backups()
        self.assertEqual(len(files), 1, files)
        self.assertTrue(files[0].name.endswith(".sql.gz"))
        self.assertEqual(stat.S_IMODE(files[0].stat().st_mode), 0o600)

    def test_a_failed_dump_leaves_no_file_and_stops_the_run(self):
        p = self.run_stack("--only", "backup", FAKE_DUMP_FAIL="1")
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("backup failed", p.stdout + p.stderr)
        self.assertEqual(self.backups(), [], "no partial dump may be left behind")

    def test_the_backup_comes_before_the_stop(self):
        # Read from the script, not a dry run: a dry run's preflight looks at whatever holds the service ports here.
        text = STACK.read_text()
        steps = re.search(r"^ALL_STEPS=\(([^)]*)\)", text, re.M).group(1).split()
        self.assertLess(steps.index("backup"), steps.index("stop"), steps)
        calls = re.findall(r"^want (\w+) && step_\1$", text, re.M)
        self.assertLess(calls.index("backup"), calls.index("stop"), calls)


if __name__ == "__main__":
    unittest.main()
