#!/usr/bin/env node
/**
 * SSR load and rate-limit check (QA1-F). Node 20+, standard library only, no installs.
 *
 *   node scripts/ssr-load.mjs --web http://localhost:3110 --api http://localhost:8080 --expect no-limit
 *   node scripts/ssr-load.mjs --web http://localhost:3111 --expect limited        # a web build WITHOUT the edge key
 *   node scripts/ssr-load.mjs --api-direct --api http://localhost:8080 --edge-key "$NIVAS_EDGE_TRUSTED_KEY"
 *   node scripts/ssr-load.mjs --rate 60 --duration 15 --web http://localhost:3000 # a light look, not the gate
 *   node scripts/ssr-load.mjs --plan --web http://localhost:3110                   # print the manifest only
 *   node scripts/ssr-load.mjs --self-test
 *
 * Page mode (default) crawls a `next start` build the way Googlebot does: every page render makes the web
 * server call the API, and the build sends `X-Nivas-Edge-Key` when it has NIVAS_EDGE_KEY. The manifest is the
 * sitemap URLs (detail pages carry the similar rail), plus landings with promoted fetches (city, locality,
 * by-owner) and `--manifest <file>` (one path or URL per line). Requests are paced at --rate renders a minute
 * (default 600, the exit criterion) with up to --concurrency in flight, for --duration seconds.
 *
 * While it runs, a sampler times the placement serve endpoint (GET /api/v1/search/promoted, with the edge key
 * when given) every --serve-every ms on the API.
 *
 * Gate (backlog QA1-F, exit criterion 6), checked with --expect:
 *   no-limit  (build with the edge key)    0 × 429 (and 0 × 503) among page renders, p95 < 1 s,
 *                                          serve p95 < 100 ms
 *   limited   (build without the key)      429 (or the 503 the page turns it into) appear: the check can see
 *                                          the problem it guards against
 * --api-direct sends the API reads itself, once with the key and once without, to show the gateway's two
 * buckets without a web build.
 *
 * Read-only: GET requests only. Refuses NIVAS_PROD_HOST, and any non-local host without --allow-remote. The
 * shared demo stack is for light looks only (--rate 60 or less); the gate runs on your own ports.
 * Exit codes: 0 gate met (or no --expect), 1 gate missed, 2 cannot run.
 */
import http from "node:http";
import { performance } from "node:perf_hooks";
import { readFileSync } from "node:fs";
import { pathToFileURL } from "node:url";

export const LANDINGS = [
  "/", "/city/bengaluru", "/rent/flats-in-bengaluru", "/rent/flats-in-koramangala-bengaluru",
  "/rent/2-bhk-flats-in-koramangala-bengaluru", "/rent/flats-in-bengaluru-by-owner", "/buy/flats-in-bengaluru",
  "/rent/flats-in-indiranagar-bengaluru", "/city/pune", "/rent/flats-in-pune",
];
const SERVE_PATH = "/api/v1/search/promoted?surfaces=SEARCH_TOP,LOCALITY_TOP&city=bengaluru" +
  "&locality=bengaluru-koramangala&listingType=RENT";
const API_READS = ["/api/v1/search?city=bengaluru&size=20", "/api/v1/places/cities", "/api/v1/home/bengaluru",
  "/api/v1/search?city=bengaluru&locality=bengaluru-koramangala&size=20"];
const UA = "Mozilla/5.0 (compatible; nivas-ssr-load/1; QA1-F)";
const LOCAL = new Set(["localhost", "127.0.0.1", "::1", "[::1]"]);

// ------------------------------------------------------------------------------------------------ pure parts

export function parseArgs(argv) {
  const o = { web: process.env.NIVAS_WEB_URL || "http://localhost:3110",
    api: process.env.NIVAS_BASE_URL || "http://localhost:8080", rate: 600, duration: 60, concurrency: 32,
    serveEvery: 500, edgeKey: process.env.NIVAS_EDGE_KEY || "", maxUrls: 2000, timeoutMs: 10000 };
  const num = (v, name) => {
    const n = Number(v);
    if (!Number.isFinite(n) || n <= 0) throw new Error(`--${name} needs a positive number`);
    return n;
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    const next = () => {
      if (i + 1 >= argv.length) throw new Error(`${a} needs a value`);
      return argv[++i];
    };
    switch (a) {
      case "--web": o.web = next(); break;
      case "--api": o.api = next(); break;
      case "--rate": o.rate = num(next(), "rate"); break;
      case "--duration": o.duration = num(next(), "duration"); break;
      case "--concurrency": o.concurrency = num(next(), "concurrency"); break;
      case "--serve-every": o.serveEvery = num(next(), "serve-every"); break;
      case "--max-urls": o.maxUrls = num(next(), "max-urls"); break;
      case "--timeout-ms": o.timeoutMs = num(next(), "timeout-ms"); break;
      case "--edge-key": o.edgeKey = next(); break;
      case "--manifest": o.manifest = next(); break;
      case "--expect": o.expect = next(); break;
      case "--json": o.json = next(); break;
      case "--api-direct": o.apiDirect = true; break;
      case "--no-serve": o.noServe = true; break;
      case "--no-sitemap": o.noSitemap = true; break;
      case "--allow-remote": o.allowRemote = true; break;
      case "--plan": o.plan = true; break;
      case "--self-test": o.selfTest = true; break;
      case "-h": case "--help": o.help = true; break;
      default: throw new Error(`unknown option ${a}`);
    }
  }
  if (o.expect && !["no-limit", "limited"].includes(o.expect)) throw new Error("--expect is no-limit or limited");
  return o;
}

/** Why the script must not run against this URL, or null (checked before any request). */
export function refusal(url, allowRemote, prodHost = process.env.NIVAS_PROD_HOST || "") {
  let u;
  try {
    u = new URL(url);
  } catch {
    return `${url} is not a URL`;
  }
  if (!["http:", "https:"].includes(u.protocol)) return `${url} is not an http(s) URL`;
  const prod = prodHost.trim().toLowerCase();
  const host = u.hostname.toLowerCase();
  if (prod && (host === prod || host.endsWith(`.${prod}`))) {
    return `${host} is the production host ($NIVAS_PROD_HOST); load checks never run there`;
  }
  if (!LOCAL.has(host) && !allowRemote) return `${host} is not local: pass --allow-remote for a staging stack`;
  return null;
}

/** <loc> values of a sitemap or sitemap index. */
export function locs(xml) {
  return [...String(xml).matchAll(/<loc>\s*([^<\s]+)\s*<\/loc>/g)].map((m) => m[1].replace(/&amp;/g, "&"));
}

/** A sitemap URL points at the public site; the crawl goes to --web with the same path and query. */
export function onto(base, loc) {
  const u = new URL(loc, base);
  const b = new URL(base);
  return new URL(u.pathname + u.search, b).toString();
}

export function percentile(values, p) {
  if (!values.length) return null;
  const s = [...values].sort((a, b) => a - b);
  return s[Math.min(s.length - 1, Math.max(0, Math.ceil((p / 100) * s.length) - 1))];
}

export function summarise(samples) {
  const statuses = {};
  for (const s of samples) statuses[s.status] = (statuses[s.status] || 0) + 1;
  const ms = samples.filter((s) => s.status > 0).map((s) => s.ms);
  return { count: samples.length, statuses, p50: percentile(ms, 50), p95: percentile(ms, 95),
    max: ms.length ? Math.max(...ms) : null, limited: (statuses[429] || 0) + (statuses[503] || 0),
    errors: statuses[0] || 0 };
}

/** The QA1-F gate: a list of failures, empty when met. */
export function gate(expect, pages, serve) {
  const out = [];
  if (expect === "no-limit") {
    if (pages.statuses[429]) out.push(`${pages.statuses[429]} page renders got 429 (expected 0)`);
    if (pages.statuses[503]) out.push(`${pages.statuses[503]} page renders got 503 (expected 0)`);
    if (pages.errors) out.push(`${pages.errors} requests failed to connect or timed out`);
    if (pages.p95 === null || pages.p95 >= 1000) out.push(`page p95 ${fmt(pages.p95)} (expected < 1 s)`);
    if (serve && serve.count && (serve.p95 === null || serve.p95 >= 100)) {
      out.push(`serve p95 ${fmt(serve.p95)} (expected < 100 ms)`);
    }
    if (serve && serve.count && serve.limited) out.push(`${serve.limited} serve calls were limited`);
  } else if (expect === "limited") {
    if (!pages.limited) out.push("no 429 (or 503) appeared: either the limit did not bite or the check cannot see it");
  }
  return out;
}

const fmt = (v) => (v === null || v === undefined ? "n/a" : `${Math.round(v)} ms`);

// ------------------------------------------------------------------------------------------------ network

async function get(url, { headers = {}, timeoutMs = 10000, body = false } = {}) {
  const started = performance.now();
  try {
    const r = await fetch(url, { headers: { "User-Agent": UA, ...headers }, redirect: "manual",
      signal: AbortSignal.timeout(timeoutMs) });
    const text = body ? await r.text() : (await r.arrayBuffer(), "");
    return { status: r.status, ms: performance.now() - started, text };
  } catch (e) {
    return { status: 0, ms: performance.now() - started, error: String(e && e.message ? e.message : e) };
  }
}

async function manifest(o) {
  const urls = new Set(LANDINGS.map((p) => new URL(p, o.web).toString()));
  if (o.manifest) {
    for (const line of readFileSync(o.manifest, "utf8").split(/\r?\n/)) {
      const t = line.trim();
      if (t && !t.startsWith("#")) urls.add(onto(o.web, t));
    }
  }
  if (!o.noSitemap) {
    const index = await get(new URL("/sitemap.xml", o.web).toString(), { body: true, timeoutMs: o.timeoutMs });
    if (index.status === 200) {
      const children = locs(index.text);
      const nested = children.filter((l) => /\.xml(\?|$)/.test(l));
      for (const l of children.filter((x) => !nested.includes(x))) urls.add(onto(o.web, l));
      for (const child of nested) {
        if (urls.size >= o.maxUrls) break;
        const r = await get(onto(o.web, child), { body: true, timeoutMs: o.timeoutMs });
        if (r.status === 200) for (const l of locs(r.text)) urls.add(onto(o.web, l));
      }
    } else {
      console.error(`sitemap.xml: HTTP ${index.status || index.error}; crawling the landings only`);
    }
  }
  return [...urls].slice(0, o.maxUrls);
}

/** Paced load: request i starts at i × (60000 / rate) ms, at most `concurrency` in flight. */
async function paced(urls, o, headers) {
  const total = Math.max(1, Math.round((o.rate * o.duration) / 60));
  const gap = 60000 / o.rate;
  const samples = [];
  const t0 = performance.now();
  let inFlight = 0;
  let behind = 0;
  const running = [];
  for (let i = 0; i < total; i++) {
    const due = t0 + i * gap;
    const wait = due - performance.now();
    if (wait > 0) await new Promise((r) => setTimeout(r, wait));
    while (inFlight >= o.concurrency) {
      behind++;
      await Promise.race(running.filter(Boolean));
    }
    inFlight++;
    const url = urls[i % urls.length];
    const p = get(url, { headers, timeoutMs: o.timeoutMs }).then((r) => {
      samples.push({ url, ...r });
      inFlight--;
      running[i] = null;
    });
    running[i] = p;
  }
  await Promise.all(running.filter(Boolean));
  const seconds = (performance.now() - t0) / 1000;
  return { samples, seconds, achieved: (samples.length / seconds) * 60, behind };
}

function sampler(o) {
  const samples = [];
  let stop = false;
  const headers = o.edgeKey ? { "X-Nivas-Edge-Key": o.edgeKey } : {};
  const done = (async () => {
    while (!stop) {
      samples.push(await get(new URL(SERVE_PATH, o.api).toString(), { headers, timeoutMs: o.timeoutMs }));
      await new Promise((r) => setTimeout(r, o.serveEvery));
    }
  })();
  return { samples, async end() { stop = true; await done; } };
}

function report(title, run, s) {
  const mix = Object.entries(s.statuses).map(([k, v]) => `${k === "0" ? "error" : k}×${v}`).join(" ");
  console.log(`${title}: ${s.count} requests in ${run.seconds.toFixed(1)} s (${Math.round(run.achieved)}/min), ` +
    `p50 ${fmt(s.p50)}, p95 ${fmt(s.p95)}, max ${fmt(s.max)}; ${mix}`);
  if (run.behind) console.log(`  the client hit --concurrency ${run.behind} times: raise it or the rate is not met`);
  const errs = run.samples.filter((x) => x.error).slice(0, 3);
  for (const e of errs) console.log(`  ${e.url}: ${e.error}`);
}

// ------------------------------------------------------------------------------------------------ self-test

async function selfTest() {
  const assert = (await import("node:assert/strict")).default;
  assert.equal(percentile([5, 1, 3, 2, 4], 50), 3);
  assert.equal(percentile([...Array(100).keys()].map((x) => x + 1), 95), 95);
  assert.equal(percentile([], 95), null);
  assert.deepEqual(locs("<urlset><url><loc> https://www.nivas.in/a?x=1&amp;y=2 </loc></url></urlset>"),
    ["https://www.nivas.in/a?x=1&y=2"]);
  assert.equal(onto("http://localhost:3110", "https://www.nivas.in/rent/flats-in-pune?page=2"),
    "http://localhost:3110/rent/flats-in-pune?page=2");
  assert.equal(refusal("http://localhost:3000", false), null);
  assert.match(refusal("https://staging.example.org", false), /--allow-remote/);
  assert.match(refusal("https://www.nivas.in", true, "nivas.in"), /production/);
  assert.throws(() => parseArgs(["--rate", "0"]));
  assert.throws(() => parseArgs(["--expect", "maybe"]));
  const fake = (statuses, ms) => statuses.map((status, i) => ({ status, ms: ms[i] }));
  assert.deepEqual(gate("no-limit", summarise(fake([200, 200], [100, 900])), summarise(fake([200], [20]))), []);
  assert.equal(gate("no-limit", summarise(fake([200, 429], [100, 100])), null).length, 1);
  assert.equal(gate("no-limit", summarise(fake([200], [1500])), null).length, 1);
  assert.equal(gate("no-limit", summarise(fake([200], [10])), summarise(fake([200], [150]))).length, 1);
  assert.deepEqual(gate("limited", summarise(fake([200, 429], [1, 1])), null), []);
  assert.equal(gate("limited", summarise(fake([200, 200], [1, 1])), null).length, 1);

  // A loopback web server: a sitemap index, one child, pages that answer 429 after 5 renders without the key.
  let renders = 0;
  const server = http.createServer((req, res) => {
    const base = `http://localhost:${server.address().port}`;
    if (req.url === "/sitemap.xml") {
      res.end(`<sitemapindex><sitemap><loc>https://www.nivas.in/sitemaps/listings/0.xml</loc></sitemap></sitemapindex>`);
    } else if (req.url === "/sitemaps/listings/0.xml") {
      res.end(`<urlset><url><loc>https://www.nivas.in/properties/a-k7m2x9qa</loc></url></urlset>`);
    } else {
      renders++;
      const trusted = req.headers["x-nivas-edge-key"] === "k";
      res.statusCode = !trusted && renders > 5 ? 429 : 200;
      res.end(base);
    }
  });
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  const web = `http://localhost:${server.address().port}`;
  const o = { ...parseArgs(["--web", web, "--rate", "1200", "--duration", "1", "--concurrency", "4"]) };
  const urls = await manifest(o);
  assert.ok(urls.includes(`${web}/properties/a-k7m2x9qa`), "sitemap URLs are rewritten onto --web");
  assert.ok(urls.includes(`${web}/rent/flats-in-bengaluru`), "the landings are in the manifest");
  const limited = summarise((await paced(urls, o, {})).samples);
  assert.equal(limited.count, 20);
  assert.ok(limited.limited > 0);
  renders = 0;
  const trusted = summarise((await paced(urls, o, { "X-Nivas-Edge-Key": "k" })).samples);
  assert.equal(trusted.limited, 0);
  server.close();
  console.log("ssr-load self-test: ok");
  return 0;
}

// ------------------------------------------------------------------------------------------------ main

async function main(argv) {
  let o;
  try {
    o = parseArgs(argv);
  } catch (e) {
    console.error(String(e.message));
    return 2;
  }
  if (o.help) {
    console.log(readFileSync(new URL(import.meta.url), "utf8").split("*/")[0]);
    return 0;
  }
  if (o.selfTest) return selfTest();
  for (const url of o.apiDirect ? [o.api] : [o.web, o.api]) {
    const why = refusal(url, o.allowRemote);
    if (why) {
      console.error(`refusing to run against ${url}: ${why}`);
      return 2;
    }
  }
  const results = { at: new Date().toISOString(), rate: o.rate, duration: o.duration };
  let failures = [];
  if (o.apiDirect) {
    if (!o.edgeKey) {
      console.error("--api-direct needs --edge-key (or NIVAS_EDGE_KEY) to compare the two buckets");
      return 2;
    }
    const urls = API_READS.map((p) => new URL(p, o.api).toString());
    const withKey = await paced(urls, o, { "X-Nivas-Edge-Key": o.edgeKey });
    const keyed = summarise(withKey.samples);
    report("API reads with the edge key", withKey, keyed);
    const without = await paced(urls, o, {});
    const plain = summarise(without.samples);
    report("API reads without the key", without, plain);
    results.apiWithKey = keyed;
    results.apiWithoutKey = plain;
    if (keyed.statuses[429]) failures.push(`${keyed.statuses[429]} keyed API reads got 429`);
    if (!plain.statuses[429]) failures.push("no 429 without the key: raise --rate above NIVAS_EDGE_PERMITS");
  } else {
    const urls = await manifest(o);
    console.log(`manifest: ${urls.length} URLs (${LANDINGS.length} landings + sitemap + --manifest)`);
    if (o.plan) {
      for (const u of urls) console.log(`  ${u}`);
      return 0;
    }
    if (o.rate > 60 && !LOCAL.has(new URL(o.web).hostname)) console.log("note: a remote stack at gate rate");
    const serve = o.noServe ? null : sampler(o);
    const run = await paced(urls, o, {});
    if (serve) await serve.end();
    const pages = summarise(run.samples);
    report("page renders", run, pages);
    const served = serve ? summarise(serve.samples) : null;
    if (served) report("serve endpoint", { seconds: run.seconds, achieved: (served.count / run.seconds) * 60,
      behind: 0, samples: serve.samples }, served);
    results.pages = pages;
    results.serve = served;
    results.slowest = [...run.samples].sort((a, b) => b.ms - a.ms).slice(0, 5).map((s) => ({ url: s.url,
      status: s.status, ms: Math.round(s.ms) }));
    failures = gate(o.expect, pages, served);
    if (run.achieved < o.rate * 0.9) failures.push(`only ${Math.round(run.achieved)} renders/min of ${o.rate}`);
  }
  if (o.json) {
    const { writeFileSync } = await import("node:fs");
    writeFileSync(o.json, JSON.stringify({ ...results, failures }, null, 2));
  }
  if (!o.expect && !o.apiDirect) {
    console.log("no --expect: figures only");
    return 0;
  }
  for (const f of failures) console.log(`FAIL ${f}`);
  console.log(failures.length ? "gate missed" : "gate met");
  return failures.length ? 1 : 0;
}

if (import.meta.url === pathToFileURL(process.argv[1] || "").href) {
  main(process.argv.slice(2)).then((code) => process.exit(code), (e) => {
    console.error(e && e.stack ? e.stack : e);
    process.exit(2);
  });
}
