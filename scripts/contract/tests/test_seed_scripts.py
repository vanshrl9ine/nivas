"""scripts/seed-demo.py and scripts/demo-billing.py: target guards, fixtures, billing data (QA1-D).

Nothing here talks to a real stack: the fixtures run against a small in-process fake of the API on an
ephemeral 127.0.0.1 port, which keeps state so a second run can prove that nothing new is created.
"""
import hashlib
import hmac
import http.server
import importlib.util
import io
import json
import os
import pathlib
import subprocess
import sys
import tempfile
import threading
import unittest
import urllib.parse
import uuid
from contextlib import redirect_stdout

ROOT = pathlib.Path(__file__).resolve().parents[3]
SEED = ROOT / "scripts" / "seed-demo.py"
BILLING = ROOT / "scripts" / "demo-billing.py"


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module  # dataclasses look the module up while the class is built
    spec.loader.exec_module(module)
    return module


seed = load("seed_demo", SEED)
billing = load("demo_billing", BILLING)

LOCALITIES = {
    "Bengaluru": ["Hebbal", "HSR Layout", "Indiranagar", "Jayanagar", "Koramangala", "Marathahalli", "Whitefield"],
    "Mumbai": ["Andheri West", "Bandra West", "Powai", "Worli"],
    "Pune": ["Baner", "Kharadi", "Wakad"],
    "Noida": ["Sector 62"],
}


class FakeApi:
    """Just enough of the API for the fixtures: accounts, plans, listings, localities, search."""

    def __init__(self):
        self.lock = threading.Lock()
        self.requests: list[tuple[str, str]] = []
        self.users: dict[str, dict] = {}       # token -> user
        self.by_email: dict[str, dict] = {}
        self.listings: dict[str, dict] = {}
        self.orders: dict[str, dict] = {}     # gateway order id -> buyer, until the signed webhook arrives
        self.puts: list[str] = []             # listing ids edited with PUT
        self.localities = {}
        for city, names in LOCALITIES.items():
            for name in names:
                lid = str(uuid.uuid4())
                self.localities[lid] = {"id": lid, "slug": name.lower().replace(" ", "-"), "name": name,
                                        "city": city, "state": "Somewhere", "latitude": 12.9, "longitude": 77.6}

    def handle(self, method, path, raw, token, signature=None):
        body = json.loads(raw) if raw else None
        with self.lock:
            self.requests.append((method, path))
            url = urllib.parse.urlparse(path)
            query = dict(urllib.parse.parse_qsl(url.query))
            parts = url.path.strip("/").split("/")[2:]  # drop api/v1
            user = self.users.get(token)
            if parts == ["auth", "register"]:
                if body["email"] in self.by_email:
                    return 409, {"error": "exists"}
                account = dict(body, id=str(uuid.uuid4()), plan=1)
                self.by_email[body["email"]] = account
                return 201, self.tokens(account)
            if parts == ["auth", "login"]:
                account = self.by_email.get(body["email"])
                return (200, self.tokens(account)) if account else (401, {"error": "bad"})
            if parts == ["auth", "me", "profile"]:
                return 404, {"error": "not yet"}
            if parts == ["localities", "cities"]:
                return 200, sorted(LOCALITIES)
            if parts == ["localities"]:
                return 200, [l for l in self.localities.values() if l["city"] == query.get("city")]
            if parts == ["payments", "webhook"]:
                expected = hmac.new(b"secret", raw, hashlib.sha256).hexdigest()
                if not hmac.compare_digest(expected, signature or ""):
                    return 401, {"status": 401, "code": "invalid_signature"}  # DEC-63
                buyer = self.orders.pop(body["payload"]["payment"]["entity"]["order_id"], None)
                if buyer:
                    buyer["plan"] = 25
                return 200, {"fulfilled": buyer is not None}
            if parts == ["search"]:
                city = query.get("city")
                total = sum(1 for l in self.listings.values()
                            if l["status"] == "ACTIVE" and (city is None or l["city"] == city))
                return 200, {"results": {"content": [], "totalElements": total}}
            if user is None:
                return 401, {"error": "unauthorised"}
            if parts == ["me", "entitlements"]:
                return 200, {"packageCode": "LISTING_25" if user["plan"] > 1 else "FREE_LISTING",
                             "listingsAllowed": user["plan"]}
            if parts == ["checkout"]:
                gateway_order = f"order_{uuid.uuid4().hex[:12]}"
                self.orders[gateway_order] = user
                return 201, {"orderId": str(uuid.uuid4()), "gateway": {"gatewayOrderId": gateway_order}}
            if parts == ["properties"] and method == "POST":
                bad = [i for i, img in enumerate(body.get("images") or []) if any(c in (img.get("url") or "") for c in "?#")]
                if bad:  # be1: a pasted photo link with ? or # is refused (image_url_has_query)
                    return 400, {"code": "validation_failed", "errors": [
                        {"field": f"images[{i}].url", "code": "image_url_has_query", "message": "no query"} for i in bad]}
                lid = str(uuid.uuid4())
                self.listings[lid] = dict(body, id=lid, owner=user["email"], status="DRAFT",
                                          ref=f"N{len(self.listings) + 1000}",
                                          locality=self.localities[body["localityId"]])
                return 201, self.detail(self.listings[lid])
            if parts == ["properties", "mine"]:
                mine = [l for l in self.listings.values() if l["owner"] == user["email"]]
                page, size = int(query.get("page", 0)), int(query.get("size", 20))
                chunk = mine[page * size:(page + 1) * size]
                return 200, {"content": [{"id": l["id"], "title": l["title"], "status": l["status"],
                                          "city": l["city"], "price": l["price"]} for l in chunk],
                             "hasNext": (page + 1) * size < len(mine)}
            if len(parts) >= 2 and parts[0] == "properties":
                listing = self.listings.get(parts[1])
                if listing is None or listing["owner"] != user["email"]:
                    return 404, {"error": "not found"}
                if parts[2:] == ["status"]:
                    if body["status"] == "ACTIVE" and self.own_twin(listing):
                        return 400, self.twin_problem()
                    listing["status"] = body["status"]
                    return 200, self.detail(listing)
                if parts[2:] == ["manage"]:
                    return 200, self.detail(listing)
                if method == "PUT":
                    edited = dict(listing, **body, locality=self.localities[body["localityId"]])
                    if edited["status"] == "ACTIVE" and self.own_twin(edited):
                        return 400, self.twin_problem()
                    self.puts.append(listing["id"])
                    listing.update(edited)
                    return 200, self.detail(listing)
                if method == "DELETE":
                    listing["status"] = "ARCHIVED"
                    return 204, None
            return 404, {"error": f"no fake for {method} {path}"}

    def tokens(self, account):
        token = uuid.uuid4().hex
        self.users[token] = account
        return {"accessToken": token, "refreshToken": token, "user": {"email": account["email"]}}

    def own_twin(self, listing):
        """be1 DEC-99 c: the same seller's live home in the locality, same deal, type and BHK, price within 5 %."""
        return any(other["id"] != listing["id"] and other["status"] == "ACTIVE" and other["owner"] == listing["owner"]
                   and other["localityId"] == listing["localityId"]
                   and all(other.get(k) == listing.get(k) for k in ("listingType", "propertyType", "bedrooms"))
                   and listing["price"] * 0.95 <= other["price"] <= listing["price"] * 1.05
                   for other in self.listings.values())

    @staticmethod
    def twin_problem():
        return {"code": "validation_failed", "errors": [
            {"field": "listing", "code": "duplicate_own_listing", "message": "You already have this home live."}]}

    @staticmethod
    def detail(listing):
        return {k: v for k, v in listing.items() if k != "owner"}


class Server:
    def __init__(self):
        self.api = FakeApi()
        api = self.api

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def respond(self):
                length = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(length) if length else b""
                token = (self.headers.get("Authorization") or "").removeprefix("Bearer ")
                status, payload = api.handle(self.command, self.path, raw, token,
                                             self.headers.get("X-Nivas-Signature"))
                data = b"" if payload is None else json.dumps(payload).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = respond

        self.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.httpd.server_address[1]}"
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    def close(self):
        self.httpd.shutdown()
        self.httpd.server_close()


class GuardTest(unittest.TestCase):
    def run_script(self, script, *args, env=None):
        return subprocess.run([sys.executable, str(script), *args], capture_output=True, text=True, timeout=60,
                              env=dict(os.environ, **(env or {})))

    def test_remote_and_production_targets_are_refused_before_any_request(self):
        server = Server()
        try:
            remote = server.url.replace("127.0.0.1", "localtest.example.org")
            for script in (SEED, BILLING):
                with self.subTest(script=script.name):
                    p = self.run_script(script, "--base-url", "https://example.org")
                    self.assertNotEqual(p.returncode, 0)
                    self.assertIn("--allow-remote", p.stderr)
                    p = self.run_script(script, "--base-url", server.url, "--allow-remote",
                                        env={"NIVAS_PROD_HOST": "127.0.0.1"})
                    self.assertNotEqual(p.returncode, 0)
                    self.assertIn("production", p.stderr)
                    p = self.run_script(script, "--base-url", remote)
                    self.assertNotEqual(p.returncode, 0)
            self.assertEqual(server.api.requests, [], "a refused run must not send anything")
        finally:
            server.close()

    def test_fixtures_only_needs_a_set(self):
        p = self.run_script(SEED, "--fixtures-only")
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("--seo-fixtures", p.stderr)


class FixturesTest(unittest.TestCase):
    def setUp(self):
        self.server = Server()
        self.dir = tempfile.TemporaryDirectory()
        self.out = pathlib.Path(self.dir.name) / "fixtures.json"

    def tearDown(self):
        self.server.close()
        self.dir.cleanup()

    def seed(self, sets):
        with redirect_stdout(io.StringIO()):
            return seed.seed_fixtures(self.server.url, "secret", sets, self.out)

    def test_seo_and_placement_fixtures_are_idempotent(self):
        first = self.seed(["seo", "placement"])
        count = len(self.server.api.listings)
        self.assertEqual(count, len(seed.SEO_FIXTURES) + len(seed.PLACEMENT_FIXTURES))
        second = self.seed(["seo", "placement"])
        self.assertEqual(len(self.server.api.listings), count, "a second run creates nothing")
        self.assertFalse(any(f["created"] for f in second["fixtures"].values()))
        self.assertEqual({k: v["id"] for k, v in first["fixtures"].items()},
                         {k: v["id"] for k, v in second["fixtures"].items()})
        self.assertEqual(json.loads(self.out.read_text())["fixtures"].keys(), second["fixtures"].keys())

    def test_seo_set_covers_rent_sale_seller_types_cities_move_and_close(self):
        manifest = self.seed(["seo"])
        listings = {l["id"]: l for l in self.server.api.listings.values()}
        combos = {(l["listingType"], f["seller"], f["city"])
                  for f in manifest["fixtures"].values() for l in [listings[f["id"]]]}
        for deal in ("RENT", "SALE"):
            for seller in ("owner", "agent"):
                for city in ("Bengaluru", "Mumbai"):
                    self.assertIn((deal, seller, city), combos)
        moved = manifest["fixtures"]["S9"]
        self.assertEqual(listings[moved["id"]]["locality"]["name"], "HSR Layout")
        self.assertEqual(moved["status"], "ACTIVE")
        self.assertEqual(manifest["fixtures"]["S10"]["status"], "ARCHIVED")
        self.assertEqual(manifest["goneRef"], manifest["fixtures"]["S10"]["ref"])

    def test_placement_preconditions(self):
        manifest = self.seed(["placement"])
        fixtures = manifest["fixtures"]
        listings = self.server.api.listings
        get = lambda code: listings[fixtures[code]["id"]]  # noqa: E731
        buyer = get("P1")  # holds CONQUEST in UAT-159

        def matches(viewed, code):
            return (viewed["city"] == buyer["city"] and viewed["listingType"] == buyer["listingType"]
                    and abs(viewed["bedrooms"] - buyer["bedrooms"]) <= 1
                    and abs(buyer["price"] - viewed["price"]) <= viewed["price"] * 0.25
                    and fixtures[code]["seller"] != fixtures["P1"]["seller"])
        self.assertTrue(matches(get("V1"), "V1"))
        for code in ("V2", "V3", "V4", "V5", "V6"):
            self.assertFalse(matches(get(code), code), code)
        comparables = [c for c in fixtures if c.startswith("C")]
        self.assertGreaterEqual(len(comparables), 5)
        for code in comparables:
            self.assertEqual((get(code)["bedrooms"], get(code)["locality"]["name"]), (3, "Koramangala"))
        self.assertTrue(get("A1").get("reraId"))
        self.assertEqual(fixtures["A1"]["seller"], "agent")
        owner_live = [f for f in fixtures.values() if f["seller"] == "owner" and f["status"] == "ACTIVE"]
        self.assertGreaterEqual(sum(1 for f in owner_live if f["city"] == "Bengaluru"), 3)
        self.assertTrue(0 < sum(1 for f in owner_live if f["city"] == "Pune") < 3)
        empty = manifest["emptyRegistryCity"]
        self.assertIn(empty, LOCALITIES)
        self.assertFalse([l for l in listings.values() if l["city"] == empty and l["status"] == "ACTIVE"])
        self.assertEqual(manifest["scopes"]["locality"], "bengaluru-koramangala")

    def test_boosted_fixtures_match_the_uat_search(self):
        # UAT-143/144 serve SEARCH_TOP for MATCHING; P1-P3 must all fall inside it or rotation cannot be seen.
        sys.path.insert(0, str(ROOT / "scripts" / "uat"))
        import placements
        matching = placements.MATCHING
        for code in ("P1", "P2", "P3"):
            _, _, city, _, deal, _, bedrooms, price, _, _ = next(f for f in seed.PLACEMENT_FIXTURES if f[0] == code)
            self.assertEqual((city.lower(), deal, bedrooms), (matching["city"], matching["listingType"],
                                                               matching["bedrooms"]), code)
            self.assertLessEqual(price, matching["maxPrice"], code)

    def test_a_live_fixture_with_an_old_price_is_repriced(self):
        first = self.seed(["placement"])
        listing = self.server.api.listings[first["fixtures"]["P2"]["id"]]
        listing["price"] = 99000  # as an older table left it on a stack
        self.server.api.puts.clear()
        second = self.seed(["placement"])
        self.assertEqual(second["fixtures"]["P2"]["id"], listing["id"])
        self.assertEqual(self.server.api.puts, [listing["id"]], "only the stale fixture is edited")
        spec_price = next(f[7] for f in seed.PLACEMENT_FIXTURES if f[0] == "P2")
        self.assertEqual(listing["price"], spec_price)
        self.assertEqual(listing["status"], "ACTIVE")

    def test_titles_and_pincodes_come_from_the_fixture_fields(self):
        self.seed(["seo", "placement"])
        for listing in self.server.api.listings.values():
            with self.subTest(title=listing["title"]):
                self.assertIn(f"{listing['bedrooms']} BHK", listing["title"])
                self.assertTrue(listing["title"].endswith(f", {listing['city']}"))
                self.assertEqual(listing["pincode"], seed.CITY_PINCODES[listing["city"]])

    def test_the_moved_fixture_is_titled_for_where_it_is_now(self):
        # PM-SEEKER-04: S9 moves to HSR Layout, and its public title must move with it.
        manifest = self.seed(["seo"])
        moved = self.server.api.listings[manifest["fixtures"]["S9"]["id"]]
        self.assertIn("HSR Layout", moved["title"])
        self.assertNotIn("Indiranagar", moved["title"] + moved["description"])
        self.assertEqual(manifest["fixtures"]["S9"]["title"], moved["title"])
        self.server.api.puts.clear()
        again = self.seed(["seo"])
        self.assertEqual(again["fixtures"]["S9"]["id"], moved["id"])
        self.assertEqual(self.server.api.puts, [], "a second run leaves the moved fixture alone")

    def test_a_moved_fixture_with_its_old_title_is_retitled_in_place(self):
        first = self.seed(["seo"])
        moved = self.server.api.listings[first["fixtures"]["S9"]["id"]]
        stale = moved["title"].replace("HSR Layout", "Indiranagar")
        moved["title"] = stale  # as an older seed left it: moved, but still titled for Indiranagar
        count = len(self.server.api.listings)
        second = self.seed(["seo"])
        self.assertEqual(len(self.server.api.listings), count, "found again by its old title, nothing new")
        self.assertEqual(second["fixtures"]["S9"]["id"], moved["id"])
        self.assertIn("HSR Layout", moved["title"])
        self.assertEqual(moved["locality"]["name"], "HSR Layout")

    def test_repair_pincodes_fixes_live_listings_in_the_wrong_city_in_place(self):
        api = self.server.api
        koramangala = next(l for l in api.localities.values() if l["name"] == "Koramangala")
        powai = next(l for l in api.localities.values() if l["name"] == "Powai")

        def listing(owner, locality, pincode, status="ACTIVE"):
            lid = str(uuid.uuid4())
            api.listings[lid] = {"id": lid, "owner": owner, "status": status, "ref": f"N{len(api.listings) + 5000}",
                                 "title": f"2 BHK Flat in {locality['name']}, {locality['city']}",
                                 "description": "A home.", "listingType": "RENT", "propertyType": "APARTMENT",
                                 "bedrooms": 2, "price": 30000 + 7000 * len(api.listings),
                                 "city": locality["city"], "pincode": pincode, "localityId": locality["id"],
                                 "locality": locality, "images": [{"url": "https://img.test/a.jpg", "position": 0}]}
            return api.listings[lid]
        with redirect_stdout(io.StringIO()):
            seed.sign_in(seed.Client(self.server.url), seed.OWNER)
            seed.sign_in(seed.Client(self.server.url), seed.AGENT)
        wrong = listing(seed.OWNER["email"], koramangala, "110432")
        wrong_agent = listing(seed.AGENT["email"], powai, "560812")
        right = listing(seed.OWNER["email"], koramangala, "560034")
        draft = listing(seed.OWNER["email"], koramangala, "400001", status="DRAFT")
        someone_else = listing("seller-x@nivas.demo", koramangala, "110001")
        with redirect_stdout(io.StringIO()) as out:
            failures = seed.repair_pincodes(self.server.url)
        self.assertEqual(failures, 0, out.getvalue())
        self.assertEqual(sorted(api.puts), sorted([wrong["id"], wrong_agent["id"]]))
        self.assertEqual(wrong["pincode"], seed.CITY_PINCODES["Bengaluru"])
        self.assertEqual(wrong_agent["pincode"], seed.CITY_PINCODES["Mumbai"])
        self.assertEqual((wrong["status"], wrong["title"], wrong["images"][0]["url"]),
                         ("ACTIVE", "2 BHK Flat in Koramangala, Bengaluru", "https://img.test/a.jpg"))
        self.assertEqual((right["pincode"], draft["pincode"], someone_else["pincode"]), ("560034", "400001", "110001"))
        with redirect_stdout(io.StringIO()):
            self.assertEqual(seed.repair_pincodes(self.server.url), 0)
        self.assertEqual(len(api.puts), 2, "a second run has nothing left to repair")

    def test_catalogue_listings_take_their_citys_pincode(self):
        for city in seed.CITY_PINCODES:
            locality = {"id": "x", "city": city, "name": "Somewhere", "state": "S", "latitude": 1, "longitude": 2}
            for index in range(6):
                with self.subTest(city=city, index=index):
                    pin = seed.build_listing(locality, index)["pincode"]
                    self.assertTrue(pin.startswith(seed.PIN_PREFIXES.get(city, "")), pin)

    def test_lifecycle_jobs_report_triggers_not_built_yet(self):
        self.server.api.by_email["admin@nivas.test"] = {"email": "admin@nivas.test", "plan": 1}
        with redirect_stdout(io.StringIO()) as out:
            statuses = seed.run_lifecycle_jobs(self.server.url, "admin@nivas.test", "x")
        self.assertEqual(set(statuses.values()), {404})
        self.assertIn("not built yet: BE1-19", out.getvalue())


class BillingDataTest(unittest.TestCase):
    def test_gateway_order_id_in_both_shapes(self):
        self.assertEqual(billing.gateway_order_id({"gatewayOrderId": "order_1"}), "order_1")
        self.assertEqual(billing.gateway_order_id({"gateway": {"gatewayOrderId": "order_2"}}), "order_2")

    def test_listing_title_and_pincode_match_the_city(self):
        self.assertEqual(billing.listing_title("Spacious", 3, "Pune"), "Spacious 3 BHK apartment for rent in Pune")
        for city in billing.TAKEOVER_CITIES + ["Bengaluru"]:
            self.assertIn(city, billing.CITY_PINCODES)
            self.assertIn(city, billing.CITY_CENTRES)
        self.assertEqual(len(set(billing.CITY_PINCODES.values())), len(billing.CITY_PINCODES))

    def test_paid_plans_disabled_says_what_to_do(self):
        class Refusing:
            def post(self, path, body=None, **kw):
                return 409, {"code": "paid_plans_disabled"}
        with self.assertRaises(SystemExit) as raised:
            billing.checkout(Refusing(), {"packageCode": "LISTING_5"})
        self.assertIn("NIVAS_PAID_PLANS_ENABLED=true", str(raised.exception))

    def test_seller_is_a_tagged_test_account(self):
        class Registering:
            token = None

            def post(self, path, body=None, **kw):
                self.sent = body
                return 201, {"accessToken": "t", "user": {"email": body["email"]}}
        api = Registering()
        billing.register_fresh_seller(api, "202612161800-abcd")
        self.assertEqual(api.sent["email"], "e2e+demobilling-202612161800-abcd-seller@nivas.test")
        self.assertIn(api.sent["email"], billing.created["accounts"])


class VerifyPhoneTest(unittest.TestCase):
    """DEC-64: demo sellers need OTP-verified phones for a reveal; the code comes from the SMS stub."""

    def test_only_a_code_newer_than_the_request_is_used(self):
        from unittest import mock
        log = [{"body": "Your Nivas code is 111111"}]

        class Client:
            def __init__(self):
                self.calls = []

            def get(self, path):
                return {"phoneVerified": False}

            def post(self, path, body=None):
                self.calls.append((path, body))
                if path.endswith("/request"):
                    log.append({"body": "Your Nivas code is 222222"})
        client = Client()
        with mock.patch.object(seed, "stub_messages", side_effect=lambda stub, phone: list(log)), \
                redirect_stdout(io.StringIO()):
            self.assertTrue(seed.verify_phone(client, {"email": "o@x", "phone": "+919000000201"}, "http://stub"))
        self.assertEqual(client.calls[-1], ("/api/v1/auth/me/phone/verify", {"phone": "+919000000201",
                                                                            "code": "222222"}))

    def test_an_already_verified_phone_is_left_alone(self):
        class Client:
            def get(self, path):
                return {"phoneVerified": True}

            def post(self, *args, **kwargs):
                raise AssertionError("nothing should be sent")
        with redirect_stdout(io.StringIO()):
            self.assertTrue(seed.verify_phone(Client(), {"email": "o@x", "phone": "+919000000201"}, "http://stub"))


if __name__ == "__main__":
    unittest.main()
