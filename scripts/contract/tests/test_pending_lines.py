"""DEC-75: every line of every qa1 pending list names an open item, its owner and its priority, and a real check.

Covers scripts/contract/pending.json (DEC-27), smoke-pending.json, it-pending.properties (DEC-33) and the UAT
*-pending.json files (DEC-65). An allowed item is an unmerged backlog ticket (BE1-10, QA1-D), an open review
finding (B1-W1-3, Q1-W1-2, W1-FE1-1) or a filed defect (W2-QA1-BE1-1, W2-QA2-FE2-5); never a decision or free
text. The owner is the lane that fixes it and must own one of the named items; the priority is P0, P1 or P2.
Whether the item is still open is checked by the integrating QA at each wave (DEC-75 e), not here.
"""
import importlib.util
import json
import pathlib
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[3]
SCRIPTS = ROOT / "scripts"
sys.path.insert(0, str(SCRIPTS / "contract"))
sys.path.insert(0, str(SCRIPTS / "uat"))

from nivas_contract import runner  # noqa: E402
from nivas_contract.sections import all_checks  # noqa: E402

from test_it_pending import contract_tests, entries  # noqa: E402


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module  # dataclasses look the module up while the class is built
    spec.loader.exec_module(module)
    return module


def json_lists():
    """(pending file, the check ids its lines may name)."""
    smoke = sys.modules.get("smoke_api") or load("smoke_api", SCRIPTS / "smoke-api.py")
    uat = {name: sys.modules.get(name) or load(name, SCRIPTS / "uat" / f"{name}.py")
           for name in ("placements", "vendors", "trust")}
    return [
        (SCRIPTS / "contract" / "pending.json", {c.id for c in all_checks()}),
        (SCRIPTS / "contract" / "smoke-pending.json", {c.id for c in smoke.CHECKS}),
        # UAT-141 is the release gate placements.py adds after the rows
        (SCRIPTS / "uat" / "placements-pending.json",
         {c.id for c in uat["placements"].CHECKS} | {"uat.placements.UAT-141"}),
        (SCRIPTS / "uat" / "vendors-pending.json", {c.id for c in uat["vendors"].CHECKS}),
        (SCRIPTS / "uat" / "trust-pending.json", {c.id for c in uat["trust"].CHECKS}),
    ]


class PendingListsTest(unittest.TestCase):
    def test_every_json_line_names_an_open_item_owner_priority_and_check(self):
        for path, ids in json_lists():
            with self.subTest(file=path.name):
                self.assertEqual(runner.validate_pending_file(path, ids), [])

    def test_every_it_pending_line_names_an_item_owner_and_priority(self):
        tests = contract_tests()
        for key, value in entries().items():
            with self.subTest(key=key):
                self.assertEqual(runner.pending_problems(key, value), [], value)
                cls, _, method = key.partition(".")
                self.assertIn(cls, tests, "unknown test class")
                if method != "*":
                    self.assertIn(method, tests[cls], "unknown test method")

    def test_reports_show_item_owner_and_priority(self):
        self.assertEqual(runner.describe_pending({"ticket": "BE1-10", "owner": "be1", "priority": "P1"}),
                         "BE1-10 (be1, P1)")
        self.assertEqual(runner.describe_pending("BE1-10 | owner=be1 | priority=P1 | sort whitelist"),
                         "BE1-10 (be1, P1) sort whitelist")


class LineCheckTest(unittest.TestCase):
    """The check itself: what DEC-75 refuses."""

    GOOD = {"ticket": "BE1-10", "owner": "be1", "priority": "P1"}

    def problems(self, **change):
        value = {**self.GOOD, **change}
        return runner.pending_problems("x", {k: v for k, v in value.items() if v is not None})

    def test_a_complete_line_passes(self):
        self.assertEqual(self.problems(), [])
        self.assertEqual(self.problems(note="any text"), [])
        for item, owner in (("B1-W1-3", "be1"), ("Q1-W1-2", "qa1"), ("W1-FE1-1", "fe1"), ("W1-QA2-2", "qa2"),
                            ("W2-QA1-BE2-1", "be2"), ("W2-QA2-FE2-5", "fe2"), ("QA1-D", "qa1")):
            with self.subTest(item=item):
                self.assertEqual(self.problems(ticket=item, owner=owner), [])

    def test_several_items_need_an_owner_of_one_of_them(self):
        self.assertEqual(self.problems(ticket="BE1-18,BE2-23"), [])
        self.assertTrue(self.problems(ticket="BE1-18,BE2-23", owner="be3"))

    def test_a_line_without_owner_or_priority_fails(self):
        self.assertTrue(self.problems(owner=None))
        self.assertTrue(self.problems(priority=None))
        self.assertTrue(self.problems(owner="backend"))
        self.assertTrue(self.problems(priority="P3"))
        self.assertTrue(self.problems(priority="high"))

    def test_a_decision_or_free_text_is_not_an_item(self):
        for ticket in ("DEC-64", "DEC-64-fe2", "the redeploy", "BE1-10 (merged)", "", "BE1-1", "B3-W1"):
            with self.subTest(ticket=ticket):
                self.assertTrue(self.problems(ticket=ticket))

    def test_unknown_fields_fail(self):
        self.assertTrue(self.problems(waitingOn="BE1-10"))

    def test_the_properties_form_needs_owner_and_priority(self):
        self.assertEqual(runner.pending_problems("x", "BE1-10 | owner=be1 | priority=P1"), [])
        self.assertEqual(runner.pending_problems("x", "BE1-10 | owner=be1 | priority=P1 | note | more"), [])
        self.assertTrue(runner.pending_problems("x", "BE1-10"))
        self.assertTrue(runner.pending_problems("x", "BE1-10 (be1)"))
        self.assertTrue(runner.pending_problems("x", "BE1-10 | owner=be1"))
        self.assertTrue(runner.pending_problems("x", "BE1-10 | priority=P1"))
        self.assertTrue(runner.pending_problems("x", "DEC-64 | owner=be3 | priority=P0"))

    def test_a_json_file_with_a_bare_string_or_an_unknown_check_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / "pending.json"
            path.write_text(json.dumps({
                "_comment": "ignored",
                "a.known": "BE1-10",
                "a.unknown": dict(self.GOOD),
                "a.prefix*": dict(self.GOOD),
                "b.none*": dict(self.GOOD),
            }))
            problems = runner.validate_pending_file(path, {"a.known", "a.prefix-1"})
        self.assertEqual(len(problems), 3, problems)
        self.assertTrue(any(p.startswith("a.known: write it as") for p in problems), problems)
        self.assertIn("a.unknown: matches no check", problems)
        self.assertIn("b.none*: matches no check", problems)


if __name__ == "__main__":
    unittest.main()
