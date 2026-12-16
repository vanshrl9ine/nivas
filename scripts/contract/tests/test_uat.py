"""scripts/uat: placements.py (QA1-J), vendors.py (QA1-K) and trust.py (QA1-L) wiring, without a stack."""
import importlib.util
import json
import pathlib
import subprocess
import sys
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[3]
UAT = ROOT / "scripts" / "uat"
sys.path.insert(0, str(UAT))


def load(name):
    spec = importlib.util.spec_from_file_location(name, UAT / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


placements = load("placements")
vendors = load("vendors")
trust = load("trust")
runner = placements.runner


class PendingFilesTest(unittest.TestCase):
    def test_every_pending_line_names_a_real_row_and_a_ticket(self):
        ids = {c.id for c in placements.CHECKS} | {"uat.placements.UAT-141"}
        data = json.loads((UAT / "placements-pending.json").read_text())
        for key, value in data.items():
            if key.startswith("_"):
                continue
            with self.subTest(key=key):
                self.assertIn(key, ids)
                self.assertRegex(value, r"BE\d-\d+")

    def test_vendor_pending_lines_name_real_rows(self):
        ids = {c.id for c in vendors.CHECKS}
        data = json.loads((UAT / "vendors-pending.json").read_text())
        for key, value in data.items():
            if not key.startswith("_"):
                with self.subTest(key=key):
                    self.assertIn(key, ids)
                    self.assertRegex(value, r"BE\d-\d+")

    def test_trust_pending_lines_name_real_rows(self):
        ids = {c.id for c in trust.CHECKS}
        data = json.loads((UAT / "trust-pending.json").read_text())
        for key, value in data.items():
            if not key.startswith("_"):
                with self.subTest(key=key):
                    self.assertIn(key, ids)
                    self.assertRegex(value, r"\b(BE\d-\d+|B\d-W\d-\d+)")  # a ticket or a review fix

    def test_every_trust_row_is_listed_or_reads_only(self):
        """A row that is not pending must be runnable today; all of QA1-L's rows wait on a ticket."""
        data = json.loads((UAT / "trust-pending.json").read_text())
        rows = [c.id for c in trust.CHECKS if c.id != "uat.trust.teardown"]
        self.assertEqual(len(rows), len(set(rows)))
        self.assertEqual(sorted(r for r in rows if r not in data), [])
        for c in trust.CHECKS:
            self.assertTrue(c.title.startswith(c.id.rsplit(".", 1)[-1]), c.id)

    def test_row_ids_are_unique_and_name_their_uat_row(self):
        ids = [c.id for c in placements.CHECKS]
        self.assertEqual(len(ids), len(set(ids)))
        for c in placements.CHECKS:
            self.assertTrue(c.title.startswith(c.id.rsplit(".", 1)[-1].split(".")[0]) or "UAT" in c.title
                            or c.id.endswith("snapshot") or "PL-" in c.title, c.id)


class ReleaseGateTest(unittest.TestCase):
    def results(self, passed):
        return [runner.Result(runner.LiveCheck(f"uat.placements.{row}", row, None), "PASS") for row in passed]

    def test_a_package_on_sale_needs_its_surface_rows(self):
        gate = placements.release_gate(self.results(["UAT-142", "UAT-143"]), {"BOOST_SEARCH", "BOOST_CITY_HOME"})
        self.assertEqual(gate.status, "FAIL")
        self.assertIn("UAT-144", gate.detail)
        self.assertIn("SEARCH_TOP out of NIVAS_PLACEMENT_SURFACES_LIVE", gate.detail)

    def test_passing_rows_or_gated_packages_pass(self):
        gate = placements.release_gate(self.results(["UAT-142", "UAT-143", "UAT-144"]), {"BOOST_SEARCH"})
        self.assertEqual(gate.status, "PASS")
        self.assertEqual(placements.release_gate([], {"LISTING_5"}).status, "PASS")

    def test_rows_owned_by_another_suite_are_named(self):
        gate = placements.release_gate([], {"ALERT_SPONSOR"})
        self.assertEqual(gate.status, "PASS")
        self.assertIn("UAT-162", gate.detail)


class MailHelpersTest(unittest.TestCase):
    MAIL = {"From": {"Address": "Hello@Nivas.in"}, "To": [{"Address": "e2e+qa1uat-r-seeker@nivas.test"}],
            "Subject": "3 new homes for your search",
            "Text": "See https://nivas.example/properties/sunny-2-bhk-k7m2x9qa?utm_source=saved_search_alert "
                    "and https://nivas.example/alerts/unsubscribe?t=v1.abc",
            "HTML": "<a href=\"https://nivas.example/search?city=bengaluru\">all</a>",
            "_headers": {"List-Unsubscribe": ["<https://nivas.example/u?t=1>"], "Message-Id": ["<x@y>"]}}

    def test_headers_are_case_insensitive_and_links_are_collected(self):
        self.assertEqual(vendors.header(self.MAIL, "message-id"), "<x@y>")
        self.assertIsNone(vendors.header(self.MAIL, "List-Unsubscribe-Post"))
        self.assertEqual(len(vendors.links(self.MAIL)), 3)
        self.assertEqual(vendors.address(self.MAIL["From"]), "hello@nivas.in")
        self.assertEqual(vendors.address(self.MAIL["To"]), "e2e+qa1uat-r-seeker@nivas.test")

    def test_developer_words_are_whole_words(self):
        self.assertTrue(vendors.DEVELOPER_WORDS.search("Paid via the mock gateway"))
        self.assertFalse(vendors.DEVELOPER_WORDS.search("Stubborn mockingbird providers"))


class TrustHelpersTest(unittest.TestCase):
    def test_decimals_and_coordinates(self):
        self.assertEqual(trust.max_decimals(12.93), 2)
        self.assertEqual(trust.max_decimals(12.935211), 6)
        self.assertEqual(trust.max_decimals(77), 0)
        found = trust.coordinates({"a": {"latitude": 12.93, "lng": 77.6}, "pins": [{"lat": 1.5, "id": 3}]})
        self.assertEqual(sorted(p for p, _ in found), [".a.latitude", ".a.lng", ".pins[0].lat"])

    def test_fake_phones_are_the_run_range_and_stable_per_run(self):
        class C:
            run_id, _cache = "r1", {}
        one = trust.fake_phones(C)
        self.assertEqual(len(one), 80)
        self.assertTrue(all(p.startswith("+9190000001") and 20 <= int(p[-2:]) <= 99 for p in one))
        C._cache = {}
        self.assertEqual(trust.fake_phones(C), one)

    def test_phone_code_ignores_codes_from_earlier_messages(self):
        from unittest import mock
        log = [{"body": "Your Nivas code is 111111"}, {"body": "Your Nivas code is 222222"}]

        class C:
            sms_stub = "http://stub"
        with mock.patch.object(trust, "stub_call", return_value=log):
            self.assertEqual(trust.sms_count(C, "+919000000120"), 2)
            self.assertEqual(trust.phone_code(C, "+919000000120", seconds=0), "222222")
            with self.assertRaises(trust.Stop):
                trust.phone_code(C, "+919000000120", seconds=0, after=2)

    def test_phone_code_needs_the_stub(self):
        class C:
            sms_stub = ""
        with self.assertRaises(trust.NotRun):
            trust.phone_code(C, "+919000000120")


class GuardTest(unittest.TestCase):
    def run_script(self, *args, env=None):
        import os
        return subprocess.run([sys.executable, *args], capture_output=True, text=True, timeout=60,
                              env=dict(os.environ, **(env or {})))

    def test_remote_and_production_are_refused(self):
        p = self.run_script(str(UAT / "placements.py"), "--base-url", "https://uat.example.org")
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("--allow-remote", p.stderr)
        p = self.run_script(str(UAT / "placements.py"), "--base-url", "https://api.nivas.in", "--allow-remote",
                            "--read-only", env={"NIVAS_PROD_HOST": "api.nivas.in"})
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("production", p.stderr)

    def test_vendor_script_is_guarded_too(self):
        p = self.run_script(str(UAT / "vendors.py"), "--base-url", "https://uat.example.org")
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("--allow-remote", p.stderr)

    def test_trust_script_is_guarded_too(self):
        p = self.run_script(str(UAT / "trust.py"), "--base-url", "https://uat.example.org")
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("--allow-remote", p.stderr)
        p = self.run_script(str(UAT / "trust.py"), "--list")
        self.assertEqual(p.returncode, 0)
        self.assertIn("uat.trust.UAT-246", p.stdout)

    def test_list_needs_no_stack(self):
        p = self.run_script(str(UAT / "placements.py"), "--list")
        self.assertEqual(p.returncode, 0)
        self.assertIn("uat.placements.UAT-238", p.stdout)


if __name__ == "__main__":
    unittest.main()
