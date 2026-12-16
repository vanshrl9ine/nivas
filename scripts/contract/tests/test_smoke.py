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


def load_smoke():
    import importlib.util
    spec = importlib.util.spec_from_file_location("smoke_api", SMOKE)
    module = importlib.util.module_from_spec(spec)
    sys.modules["smoke_api"] = module  # dataclasses look the module up while the class is built
    spec.loader.exec_module(module)
    return module


class ProductionProfileTest(unittest.TestCase):
    """QA1-M: production runs read-only; a write flag is refused before any request."""

    def test_write_flags_are_refused_before_any_request(self):
        # TEST-NET-1: a request would hang or fail differently; the refusal names that nothing was sent.
        for extra in (["--write"], ["--write", "--allow-remote"]):
            r = run("--profile", "production", "--base-url", "http://192.0.2.1:8080", *extra)
            self.assertEqual(r.returncode, 2, r.stdout + r.stderr)
            self.assertIn("nothing was sent", r.stderr)
        r = run("--read-only", "--write", "--base-url", "http://192.0.2.1:8080")
        self.assertEqual(r.returncode, 2)

    def test_the_profile_is_anonymous_gets_plus_web(self):
        smoke = load_smoke()
        ids = {c.id for c in smoke.CHECKS}
        chosen = {i for i in ids if smoke.in_production_profile(i)}
        self.assertTrue({"smoke.web.robots", "smoke.web.readiness", "smoke.edge.noindex", "smoke.detail.no-pii"}
                        <= chosen)
        for excluded in ("smoke.services.identity", "smoke.services.lead", "smoke.promoted.beacon",
                         "smoke.promoted.click", "smoke.services.otp"):
            self.assertIn(excluded, ids)
            self.assertNotIn(excluded, chosen)
        self.assertFalse([c.id for c in smoke.CHECKS if c.writes and c.id in chosen])
        r = run("--profile", "production", "--list")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertNotIn("smoke.services.identity", r.stdout)

    def test_only_gets_leave_the_client(self):
        smoke = load_smoke()
        sent = []

        class Client:
            def request(self, method, path, *args, **kwargs):
                sent.append((method, path))
                return "ok"
        c = Client()
        smoke.guard_reads_only(c)
        self.assertEqual(c.request("GET", "/robots.txt"), "ok")
        for method in ("POST", "PUT", "PATCH", "DELETE"):
            with self.assertRaises(smoke.Stop):
                c.request(method, "/api/v1/checkout")
        self.assertEqual(sent, [("GET", "/robots.txt")])

    def test_web_checks_against_a_local_site(self):
        import threading
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
        smoke = load_smoke()
        pages = {
            "/robots.txt": ("text/plain",
                            "User-agent: *\nDisallow: /admin\nSitemap: https://www.nivas.test/sitemap.xml\n"),
            "/sitemap.xml": ("application/xml", "<sitemapindex><sitemap><loc>https://www.nivas.test/sitemaps/l/0.xml"
                                                "</loc></sitemap></sitemapindex>"),
            "/sitemaps/l/0.xml": ("application/xml", "<urlset><url><loc>https://www.nivas.test/properties/a-k7m2x9qa"
                                                     "</loc></url><url><loc>https://www.nivas.test/rent/flats-in-pune"
                                                     "</loc></url></urlset>"),
            "/properties/a-k7m2x9qa": ("text/html", '<link rel="canonical" href="https://www.nivas.test/p"><script '
                                                    'type="application/ld+json">{"name":"2 BHK"}</script>'),
            "/rent/flats-in-pune": ("text/html", '<link rel="canonical" href="https://www.nivas.test/rent/x">'),
            "/": ("text/html", "home"),
        }

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                kind, body = pages.get(self.path, ("text/plain", "missing"))
                self.send_response(200 if self.path in pages else 404)
                self.send_header("Content-Type", kind)
                self.send_header("X-Content-Type-Options", "nosniff")
                self.send_header("Referrer-Policy", "strict-origin-when-cross-origin")
                self.end_headers()
                self.wfile.write(body.encode())

            def log_message(self, *args):
                pass
        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            ctx = smoke.SmokeCtx("http://127.0.0.1:9", production=True,
                                 web_url=f"http://127.0.0.1:{server.server_address[1]}")
            web = [c for c in smoke.CHECKS if c.id.startswith("smoke.web.") and c.id != "smoke.web.readiness"]
            results = smoke.runner.run_checks(ctx, web, {})
            self.assertEqual({r.check.id: r.status for r in results},
                             {c.id: "PASS" for c in web}, [r.detail for r in results])
            pages["/robots.txt"] = ("text/plain", "User-agent: *\nDisallow: /\n")
            pages["/properties/a-k7m2x9qa"] = ("text/html", '<meta name="robots" content="noindex">')
            ctx = smoke.SmokeCtx("http://127.0.0.1:9", production=True,
                                 web_url=f"http://127.0.0.1:{server.server_address[1]}")
            results = {r.check.id: r.status for r in smoke.runner.run_checks(ctx, web, {})}
            self.assertEqual(results["smoke.web.robots"], "FAIL")
            self.assertEqual(results["smoke.web.listing"], "FAIL")
        finally:
            server.shutdown()
            server.server_close()
