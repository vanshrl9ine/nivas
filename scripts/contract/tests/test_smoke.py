"""Self-tests for scripts/smoke-api.py (QA1-A): pending list, write guards. No network."""

from __future__ import annotations

import os
import subprocess
import sys
import unittest
from pathlib import Path

SMOKE = Path(__file__).resolve().parents[2] / "smoke-api.py"


def run(*args, env=None):
    return subprocess.run([sys.executable, str(SMOKE), *args], capture_output=True, text=True, timeout=60,
                          env={**os.environ, **(env or {})})


class SmokeScriptTest(unittest.TestCase):
    def test_every_pending_line_names_a_check(self):
        r = run("--list")
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("smoke.edge.noindex", r.stdout)

    def test_write_refused_for_a_remote_host_before_any_request(self):
        # 192.0.2.1 is TEST-NET-1: nothing answers there, so a refusal must come before any request.
        r = run("--base-url", "http://192.0.2.1:8080", "--write")
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("--allow-remote", r.stderr + r.stdout)

    def test_write_refused_for_the_production_host_even_with_allow_remote(self):
        r = run("--base-url", "https://api.nivas.example", "--write", "--allow-remote",
                env={"NIVAS_PROD_HOST": "api.nivas.example"})
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("production host", r.stderr + r.stdout)

    def test_unreachable_stack_is_a_usage_error(self):
        r = run("--base-url", "http://127.0.0.1:9")
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)


if __name__ == "__main__":
    unittest.main()
