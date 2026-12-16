"""Every line of scripts/contract/it-pending.properties names a real contract or launch IT (DEC-33)."""
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[3]
PENDING = ROOT / "scripts" / "contract" / "it-pending.properties"


def entries():
    out = {}
    for line in PENDING.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        key, _, value = line.partition("=")
        out[key.strip()] = value.strip()
    return out


def contract_tests():
    tests = {}
    for path in (p for pattern in ("*ContractIT.java", "*LaunchIT.java")
                 for p in ROOT.glob("services/*/src/test/java/**/" + pattern)):
        source = path.read_text(encoding="utf-8")
        methods = set(re.findall(r"@Test\s+(?:@Order\(\d+\)\s+)?void\s+(\w+)\s*\(", source))
        tests[path.stem] = methods
    return tests


class ItPendingTest(unittest.TestCase):
    def test_every_line_names_a_test_and_a_ticket(self):
        tests = contract_tests()
        self.assertTrue(tests, "no *ContractIT.java found")
        for key, ticket in entries().items():
            with self.subTest(key=key):
                # a backlog ticket (BE2-19) or a review finding with its own fix (B1-W1-3)
                self.assertRegex(ticket, r"\b((BE|FE|QA)\d-\d\d|B\d-W\d-\d+)\b",
                                 "the value names the ticket it waits on")
                cls, _, method = key.partition(".")
                self.assertIn(cls, tests, "unknown test class")
                if method != "*":
                    self.assertIn(method, tests[cls], "unknown test method")

    def test_every_contract_it_uses_the_pending_interceptor(self):
        for path in (p for pattern in ("*ContractIT.java", "*LaunchIT.java")
                     for p in ROOT.glob("services/*/src/test/java/**/" + pattern)):
            with self.subTest(path=path.name):
                self.assertRegex(path.read_text(encoding="utf-8"), r"@ExtendWith\(\w+\.Pending\.class\)")


if __name__ == "__main__":
    unittest.main()
