"""scripts/cleanup-test-data.py: matching rules and the read-only default (QA1-C)."""
import importlib.util
import json
import pathlib
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[3]
SCRIPT = ROOT / "scripts" / "cleanup-test-data.py"
spec = importlib.util.spec_from_file_location("cleanup", SCRIPT)
cleanup = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cleanup)

CITIES = {"bengaluru", "mumbai", "pune"}


class CleanupRulesTest(unittest.TestCase):
    def test_test_titles_and_cities_match(self):
        for title, city in [("Webfix field errors check listing", "Bengaluru"),
                            ("QA Bright 2 BHK near metro station", "bengaluru"),
                            ("E2E qa1-202612161709-b3ee smoke 2 BHK", "Bengaluru"),
                            ("Maximizer QA listing A", "qatown18588"), ("UAT-238 boost", "Mumbai")]:
            with self.subTest(title=title):
                self.assertTrue(cleanup.reasons({"title": title, "city": city}, CITIES))
        self.assertIn("test city qacityf0143", cleanup.reasons({"title": "Flat", "city": "qacityf0143"}, CITIES))
        self.assertTrue(cleanup.reasons({"title": "Flat", "city": "Atlantis"}, CITIES))

    def test_real_listings_do_not_match(self):
        for title in ["Bright 2 BHK in Koramangala", "Quiet 3 BHK near the lake", "Qutub view studio"]:
            with self.subTest(title=title):
                self.assertEqual(cleanup.reasons({"title": title, "city": "Bengaluru", "citySlug": "bengaluru"},
                                                 CITIES), [])

    def test_manifest_is_read_per_stack(self):
        with tempfile.TemporaryDirectory() as d:
            path = pathlib.Path(d) / "left.jsonl"
            path.write_text(json.dumps({"runId": "r1", "baseUrl": "http://x", "items": [
                {"kind": "account", "email": "e2e+qa1-r1-owner@nivas.test"}]}) + "\nnot json\n")
            self.assertEqual(len(cleanup.read_manifest(path)), 1)

    def test_dry_run_is_the_default_and_stops_on_an_unreachable_stack(self):
        p = subprocess.run([sys.executable, str(SCRIPT), "--base-url", "http://127.0.0.1:9",
                            "--manifest", "/nonexistent"], capture_output=True, text=True, timeout=60)
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("nothing was changed", p.stdout + p.stderr)


if __name__ == "__main__":
    unittest.main()
