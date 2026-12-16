"""Self-tests for the contract kit (standard library only).

    python3 -m unittest discover -s scripts/contract/tests -v
"""

from __future__ import annotations

import copy
import io
import sys
import time
import unittest
from pathlib import Path

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

import fixture_server  # noqa: E402
from nivas_contract import fixtures, gstin, pii, runner, schema, slugs, tokens  # noqa: E402
from nivas_contract.sections import all_checks  # noqa: E402
from nivas_contract.sections.common import FIXED_IAT, PROPERTY_SUMMARY, problem  # noqa: E402

DOCS = fixtures.load()
REG = fixtures.shape_registry()


def all_fixtures():
    for doc in DOCS.values():
        yield from doc["fixtures"].items()


class FixtureFiles(unittest.TestCase):
    def test_every_fixture_validates(self):
        n, errs = fixtures.validate_all(DOCS)
        self.assertGreater(n, 200)
        self.assertEqual(errs, [])

    def test_committed_json_is_up_to_date(self):
        self.assertEqual(fixtures.stale(), [], "run: python3 scripts/contract/run.py --build-fixtures")

    def test_pending_entries_name_real_checks(self):
        ids = {c.id for c in all_checks()}
        for key in runner.load_pending():
            self.assertTrue(key in ids or (key.endswith("*") and any(i.startswith(key[:-1]) for i in ids)), key)

    def test_identical_requests_need_a_scenario(self):
        seen = {}
        for fid, f in all_fixtures():
            if not f.get("scenario"):
                k = fixtures.request_key(f)
                self.assertNotIn(k, seen, f"{fid} and {seen.get(k)}")
                seen[k] = fid

    def test_broken_fixture_missing_ref_fails(self):
        docs = copy.deepcopy(DOCS)
        f = docs["3.4-search.json"]["fixtures"]["search.bengaluru.rent"]
        del f["response"]["body"]["results"]["content"][0]["ref"]
        n, errs = fixtures.validate_all(docs)
        self.assertTrue(any("search.bengaluru.rent" in e and "ref" in e for e in errs), errs)

    def test_removing_any_required_field_fails(self):
        """Every required key of every fixture (bodies of every documented error code included) is enforced."""
        checked = 0
        for fid, f in all_fixtures():
            shape = fixtures.resolve_shape(f["shape"], REG)
            body = f["response"].get("body")
            for path in schema.required_paths(shape, body):
                broken = schema.without(body, path)
                with self.subTest(fixture=fid, missing=".".join(map(str, path))):
                    self.assertNotEqual(schema.validate(shape, broken), [])
                checked += 1
        self.assertGreater(checked, 1000)

    def test_every_error_fixture_is_a_problem_with_its_code(self):
        for fid, f in all_fixtures():
            st = f["response"]["status"]
            if st >= 400 and f["shape"].startswith("problem:"):
                code = f["shape"].split(":")[1].split("+")[0]
                body = f["response"]["body"]
                with self.subTest(fixture=fid):
                    self.assertEqual(body["code"], code)
                    self.assertEqual(body["status"], st)
                    if not fixtures._PROBLEM.match(f["shape"]):
                        continue
                    for k in ("type", "title", "status", "detail", "code", "timestamp"):
                        self.assertEqual(schema.validate(problem(code, st), {x: v for x, v in body.items() if x != k})
                                         != [], True, f"{fid} without {k}")

    def test_wrong_code_or_status_fails(self):
        body = DOCS["3.5-leads.json"]["fixtures"]["reveal.listing_not_found"]["response"]["body"]
        self.assertEqual(schema.validate(problem("listing_not_found", 404), body), [])
        self.assertNotEqual(schema.validate(problem("not_found", 404), body), [])
        self.assertNotEqual(schema.validate(problem("listing_not_found", 410), body), [])

    def test_public_fixtures_carry_no_personal_data(self):
        for fid, f in all_fixtures():
            if not f.get("private") and f["request"].get("auth") in (None, "edge"):
                with self.subTest(fixture=fid):
                    self.assertEqual(pii.pii_findings(f["response"].get("body")), [])

    def test_summary_rejects_owner_contact(self):
        s = DOCS["3.4-search.json"]["fixtures"]["search.bengaluru.rent"]["response"]["body"]["results"]["content"][0]
        self.assertEqual(schema.validate(PROPERTY_SUMMARY, s), [])
        self.assertNotEqual(schema.validate(PROPERTY_SUMMARY, {**s, "ownerPhone": "+919812345678"}), [])
        self.assertNotEqual(schema.validate(PROPERTY_SUMMARY, {**s, "verified": True}), [])  # DEC-05
        self.assertNotEqual(schema.validate(PROPERTY_SUMMARY, {**s, "ref": "ABCDEFGH"}), [])


class Tokens(unittest.TestCase):
    CLAIMS = {"p": "7a110000-0000-4000-8000-000000000001", "s": "SEARCH_TOP",
              "l": "19574e64-c30e-413e-8464-0b9e785fc5af", "k": "bengaluru", "n": 1, "c": "WEB"}

    def test_round_trip(self):
        t = tokens.sign("promo", self.CLAIMS)
        self.assertRegex(t, schema.TOKEN_RE)
        p = tokens.verify("promo", t)
        self.assertEqual(p["s"], "SEARCH_TOP")
        self.assertEqual(p["exp"] - p["iat"], tokens.TTL_SECONDS[("promo", "WEB")])

    def test_rejections(self):
        t = tokens.sign("promo", self.CLAIMS)
        body, sig = t.rsplit(".", 1)
        self.assertIsNone(tokens.verify("promo", f"{body}.{'A' if sig[0] != 'A' else 'B'}{sig[1:]}"))
        self.assertIsNone(tokens.verify("unsub", t))  # wrong purpose
        self.assertIsNone(tokens.verify("promo", tokens.sign("promo", self.CLAIMS, secret="another-secret")))
        old = tokens.sign("promo", self.CLAIMS, ttl_seconds=60, iat=int(time.time()) - 3600)
        self.assertIsNone(tokens.verify("promo", old))
        self.assertIsNotNone(tokens.verify("promo", old, check_expiry=False))
        self.assertIsNone(tokens.verify("promo", "v1.garbage.token"))
        p = tokens.decode(t)
        self.assertIsNone(tokens.verify("promo", t, now=p["exp"]))  # expired at exp (DEC-21)
        self.assertIsNotNone(tokens.verify("promo", t, now=p["exp"] - 1))

    def test_dev_secrets_match_commons(self):
        for purpose in tokens.PURPOSES:  # SignedTokens.devSecret(purpose), DEC-21
            self.assertEqual(tokens.DEV_DEFAULTS[purpose], f"dev-only-{purpose}-token-secret-change-me-0123456789")

    def test_hmac_covers_version_and_payload(self):
        import hashlib
        import hmac
        t = tokens.sign("unsub", {"s": "SEARCH"}, iat=FIXED_IAT)
        _, body, sig = t.split(".")
        mac = hmac.new(tokens.secret_for("unsub").encode(), f"v1.{body}".encode(), hashlib.sha256).digest()
        self.assertEqual(tokens.b64url(mac), sig)
        self.assertNotIn("=", t)

    def test_published_examples(self):
        ex = DOCS["3.10-placements.json"]["examples"]["tokens"]
        self.assertIsNotNone(tokens.verify("promo", ex["webValid"], check_expiry=False))
        self.assertIsNone(tokens.verify("promo", ex["webExpired"], now=ex["iat"]))
        self.assertIsNotNone(tokens.verify("promo", ex["webExpired"], check_expiry=False))
        for bad in ("forgedSignature", "wrongSecret", "wrongPurpose"):
            with self.subTest(bad):
                self.assertIsNone(tokens.verify("promo", ex[bad], check_expiry=False))
        for channel in ("email", "inApp"):
            self.assertIsNotNone(tokens.verify("promo", ex[channel], check_expiry=False))


class Oracles(unittest.TestCase):
    def test_listing_slugs(self):
        s = slugs.listing_slug
        self.assertEqual(s("APARTMENT", "RENT", 2, "koramangala", "bengaluru"),
                         "2-bhk-apartment-for-rent-in-koramangala-bengaluru")
        self.assertEqual(s("STUDIO", "RENT", 1, "koramangala", "bengaluru"),
                         "studio-apartment-for-rent-in-koramangala-bengaluru")
        self.assertEqual(s("PLOT", "SALE", 3, None, "pune"), "residential-plot-for-sale-in-pune")
        self.assertEqual(s("OFFICE", "RENT", None, "koramangala", "bengaluru"),
                         "office-space-for-rent-in-koramangala-bengaluru")
        self.assertEqual(s("APARTMENT", "SALE", 0, None, "pune"), "apartment-for-sale-in-pune")
        self.assertEqual(s("SHOP", "SALE", 2, None, "pune"), "shop-for-sale-in-pune")  # DEC-23
        long = s("INDEPENDENT_HOUSE", "SALE", 4, "a-very-long-locality-name-that-keeps-going-and-going", "navi-mumbai")
        self.assertLessEqual(len(long), 80)
        self.assertFalse(long.endswith("-"))
        self.assertRegex(long, schema.SLUG_RE)

    def test_gstin(self):
        self.assertTrue(gstin.is_valid("29ABCDE1234F1ZW"))
        self.assertTrue(gstin.is_valid("27ABCDE1234F1Z0"))
        self.assertFalse(gstin.is_valid("29ABCDE1234F1Z5"))  # T-26
        self.assertFalse(gstin.is_valid("29abcde1234f1zw"))
        self.assertFalse(gstin.is_valid("29ABCDE1234F1Z"))
        self.assertEqual(gstin.state_code("29ABCDE1234F1ZW"), "29")

    def test_pii_scanner(self):
        self.assertTrue(pii.pii_findings({"a": "call +91 9812345678"}))
        self.assertTrue(pii.pii_findings({"a": ["reach me on 9812345678 today"]}))
        self.assertTrue(pii.pii_findings({"contact": "someone@example.com"}))
        # Review Q1-W0-1: formatted numbers, incl. the §3.5 displayPhone format, and 12-digit integers.
        for leaked in ("+91 98765 43210", "98765 43210", "98765-43210", "+91-98765-43210", "919876543210",
                       "call 98765 43210 after 6", "+91 9876543210", "+919876543210"):
            with self.subTest(leaked=leaked):
                self.assertTrue(pii.pii_findings({"description": leaked}))
        self.assertTrue(pii.pii_findings({"contactNumber": 919876543210}))
        self.assertEqual(pii.pii_findings({"amountPaise": 919876543210, "pincode": "560 034", "year": "2026 12345"}),
                         [])
        self.assertEqual(pii.pii_findings({"price": 9812345678, "ref": "k7m2x9qa", "pin": "560034"}), [])
        found = pii.pii_findings({"a": "+919812345678"})[0]
        self.assertNotIn("9812345678", found)  # findings are masked
        self.assertEqual(pii.exponent_numbers('{"price": 1.54E7, "ok": 15400000}'), ["1.54E7"])

    def test_cache_control_parsing(self):
        self.assertEqual(runner.parse_cache_control("public, max-age=60, s-maxage=300"),
                         {"public": None, "max-age": "60", "s-maxage": "300"})


class MockPassesTheChecks(unittest.TestCase):
    """The live checks run against the reference fixture server: every check passes or is FIXED.

    This is what qa2's mock must also achieve (QA1-B/QA1-H acceptance)."""

    @classmethod
    def setUpClass(cls):
        cls.srv = fixture_server.serve(0)
        cls.base = f"http://127.0.0.1:{cls.srv.server_address[1]}"

    @classmethod
    def tearDownClass(cls):
        cls.srv.shutdown()
        cls.srv.server_close()

    def test_all_checks(self):
        ctx = runner.Ctx(self.base, write=True, fixture_refs=True, edge_key="qa1-fixture-edge-key")
        results = runner.run_checks(ctx, all_checks(), runner.load_pending())
        out = io.StringIO()
        runner.report(results, out=out)
        allowed_notrun = {"3.5.reveal-unverified-phone"}  # the mock's accounts have verified phones
        bad = [r for r in results if r.status in ("FAIL", "PENDING")
               or (r.status == "NOTRUN" and r.check.id not in allowed_notrun)]
        self.assertEqual(bad, [], out.getvalue())
        self.assertEqual(len(results), len(all_checks()))
        self.assertGreater(sum(r.status in ("PASS", "FIXED") for r in results), 100)

    def test_a_broken_mock_fails_the_checks(self):
        from http.server import ThreadingHTTPServer
        import threading
        docs = copy.deepcopy(DOCS)
        for fid in ("search.bengaluru", "search.all"):
            for card in docs["3.4-search.json"]["fixtures"][fid]["response"]["body"]["results"]["content"]:
                del card["ref"]
        srv = ThreadingHTTPServer(("127.0.0.1", 0), fixture_server.make_handler(fixture_server.index(docs)))
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        try:
            ctx = runner.Ctx(f"http://127.0.0.1:{srv.server_address[1]}", fixture_refs=True)
            checks = [c for c in all_checks() if c.id in ("3.4.search-shape", "3.2.seo-detail-live")]
            results = runner.run_checks(ctx, checks, {})
        finally:
            srv.shutdown()
            srv.server_close()
        self.assertEqual({r.check.id: r.status for r in results},
                         {"3.4.search-shape": "FAIL", "3.2.seo-detail-live": "FAIL"},
                         [(r.check.id, r.detail) for r in results])

    def test_gateway_behaviour(self):
        from nivas_contract.http import Client
        c = Client(self.base)
        r = c.request("GET", "/internal/places")
        self.assertEqual(r.status, 404)
        self.assertEqual(r.headers.get("X-Robots-Tag"), "noindex")
        r = c.request("POST", "/api/v1/analytics/promotion-clicks", body={"token": "x"})
        self.assertEqual(r.status, 401)
        r = c.request("GET", "/api/v1/auth/me")
        self.assertEqual(r.status, 401)
        r = c.request("GET", "/api/v1/auth/me", headers={"X-Nivas-Fixture": "auth.me.agent",
                                                         "Authorization": "Bearer fixture.agent"})
        self.assertEqual((r.json or {}).get("role"), "AGENT")


if __name__ == "__main__":
    unittest.main()
