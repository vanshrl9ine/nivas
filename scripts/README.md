# Scripts

Python 3 standard library only unless noted. Run from the repository root.

| Script | What it does | Writes data? |
|---|---|---|
| `smoke-api.py` | API smoke test of a deployed stack (test-strategy §2.3, QA1-A) | only with `--write` |
| `contract/run.py` | API contract checks and the shared fixtures for qa2's mock (backlog §3; see `contract/README.md`) | only with `--write` |
| `stubs/*.py` | Razorpay, SMS and GA Measurement Protocol stub servers on 9109/9119/9129 (see `stubs/README.md`) | no |
| `cleanup-test-data.py` | lists test data on a shared stack (dry run); `--apply` only with DEC-07 approval (runbook `docs/runbooks/test-data-cleanup.md`, QA1-C) | only with `--apply` |
| `seed-demo.py` | seeds the demo accounts and listings, and the SEO and placement fixtures (QA1-D) | yes (local; `--allow-remote` for staging; never production) |
| `demo-billing.py` | walks the paid-plan journey end to end against the mock gateway (QA1-D) | yes (local; `--allow-remote` for staging; never production) |
| `uat/placements.py` | placement API UAT rows UAT-139…171, 238 (QA1-J) | buys placements, tears them down (UAT-238); `--read-only` |
| `uat/vendors.py` | vendor UAT rows: Mailpit, SMS/Razorpay/GA stubs, uploads, production guard (QA1-K) | tagged accounts and `UAT qa1-<run>` listings, archived at the end |
| `uat/trust.py` | trust, account and seeker API UAT rows UAT-199…230, UAT-239 (DEC-64), and P2-in rows UAT-240…246 (QA1-L) | tagged accounts and `UAT qa1-<run>` listings, archived at the end; `--read-only` |
| `rc/redeploy-shared-stack.sh` | redeploys a nivas checkout onto the shared demo stack: build, stop by pid, back up, start, backfill, readiness (bash) | yes: migrates the shared databases and republishes events; only on the coordinator's word |
| `rc/redeploy-shared-web.sh` | redeploys a nivas-web checkout as the shared website on :3000 (bash) | no data; replaces the running website |
| `ssr-load.mjs` | SSR crawl at 600 renders/min: edge key lifts the limit, no key shows 429; serve p95 (Node, QA1-F) | no (GET only) |
| `load-test.js` | k6 load profile (k6 is not installed here) | no |
| `env.sh` | `source` it to put JDK 21 on the path (be1 owns it) | — |

## API smoke (`smoke-api.py`)

```sh
python3 scripts/smoke-api.py                                  # read-only against http://localhost:8080
python3 scripts/smoke-api.py --base-url https://api.staging.example --rc --junit smoke.xml
python3 scripts/smoke-api.py --write                          # plus a tagged write journey, cleaned up
python3 scripts/smoke-api.py --list                           # checks and the ticket each pending one waits on
```

- About 40 checks in a couple of seconds (the write journey adds a few seconds of waiting for the search index):
  one read per service through the gateway; cities; home and its cache headers and 304; status codes for unknown,
  malformed and too-deep requests; the public listing detail (fields and no personal data); SEO detail, resolver
  and 410; sitemap listing feed (sampled refs answer 200) and buckets; places; promoted serving (only ACTIVE
  listings matching the query); the counting and click intake refusing forged tokens; `/media/config`; package
  gating and no paid "verified"; `/internal/**` and `/actuator/prometheus` not reachable at the edge; the
  gateway's problem+json; the test-data guard; a phone/email scan over every anonymous GET body; and
  `X-Robots-Tag: noindex` on every response.
- Lines: `PASS`, `FAIL`, `WARN` (the test-data guard outside `--rc`), `PENDING` (waiting on an open item listed in
  `contract/smoke-pending.json`), `FIXED` (listed but passes: delete the line), `NOTRUN` (needs `--write`,
  `--gone-ref`, credentials). Exit 1 on any `FAIL`; `--strict` also fails on `PENDING`, `FIXED`, `NOTRUN`.
- `--write` registers `e2e+qa1-<runId>-{owner,seeker}@nivas.test`, publishes `E2E qa1-<runId> smoke 2 BHK`,
  sends one signed-in enquiry, buys LISTING_5 through the signed mock webhook (`NIVAS_WEBHOOK_SECRET`, else the
  dev default), then archives the listing and deletes the accounts in a `finally` block. Until account deletion
  exists (BE3-04) the accounts and the order stay; they are printed and appended to
  `$NIVAS_RUN_DIR/test-data-left.jsonl` (no secrets) for `cleanup-test-data.py`. It is refused for a non-local host
  without `--allow-remote`, and always for `$NIVAS_PROD_HOST`.
- Signed-in reads use the demo accounts on localhost, else `NIVAS_CONTRACT_{SEEKER,OWNER}_EMAIL` / `_PASSWORD`.
- Budgets: a run makes about 6 searches (the shared limit is 60 a minute per IP), no OTP and no anonymous
  enquiry. `--edge-key` (or `NIVAS_INTERNAL_API_KEY`) adds the edge-key half of the click-intake check.

### Production read-only smoke (`--profile production`, QA1-M)

```sh
python3 scripts/smoke-api.py --profile production --read-only --base-url https://api.nivas.in \
    --web-url https://www.nivas.in --paid-plans off --junit prod-smoke.xml
python3 scripts/smoke-api.py --profile production --list      # the subset it runs
```

- Run after each deploy (UAT-237 checklist input). Only anonymous GET checks (services, cities, home and 304,
  status codes, public detail without personal data, SEO detail and resolver, sitemap feeds, promoted serve,
  media config, package gating, edge refusals, noindex on API responses, the personal-data scan) plus web checks:
  `robots.txt` (sitemap named, `/admin` out, site not blocked), the sitemap index and children, one listing page
  and one landing from the sitemap (200, no `X-Robots-Tag: noindex` or robots meta, a canonical link, JSON-LD
  without contacts), the home page's security headers, and `--readiness-url` (monetization's readiness on its
  private management port) reporting `payments: enabled` exactly when `--paid-plans on`.
- Never signs in and never writes: `--write` with this profile exits 2 before any request, and a guard refuses
  any method other than GET before it is sent. The test-data guard fails (as with `--rc`).

## Demo data and fixtures (`seed-demo.py`, `demo-billing.py`, QA1-D)

```sh
python3 scripts/seed-demo.py                                              # demo catalogue on localhost
python3 scripts/seed-demo.py --sms-stub http://127.0.0.1:9119             # also OTP-verify the demo phones
python3 scripts/seed-demo.py --fixtures-only --seo-fixtures --placement-fixtures
python3 scripts/seed-demo.py --fixtures-only --lifecycle-jobs             # ADMIN job triggers (T-27)
python3 scripts/demo-billing.py                                           # paid-plan walkthrough
```

- Both refuse a non-local `--base-url` without `--allow-remote`, and any URL on `$NIVAS_PROD_HOST`, before the
  first request. Checkout needs `NIVAS_PAID_PLANS_ENABLED=true` on monetization; a 409 `paid_plans_disabled`
  stops with that hint. Both read the gateway order id at the top level or in the `gateway` block (BE2-19).
- DEC-64: a reveal shows a seller's number only once it is OTP-verified. With `--sms-stub` (the stack sending SMS
  through `scripts/stubs`) the demo owner, agent and seeker phones are verified from the stub's codes; without
  it a reveal on the demo listings answers 403 `seller_enquiries_only`.
- Fixtures belong to `fixture-owner@nivas.demo` (OWNER) and `fixture-agent@nivas.demo` (AGENT), each on
  LISTING_25. Titles are built from each listing's own fields and pincodes are per city. A re-run finds every
  fixture by its exact title and creates nothing. Ids, refs, slugs and statuses go to `--fixtures-out`
  (default `$NIVAS_RUN_DIR/fixtures.json`), with `goneRef` (S10) for `--gone-ref` and `emptyRegistryCity`.
  - `--seo-fixtures`: S1–S8 rent and sale per seller type in Bengaluru and Mumbai; S9 moves from Indiranagar to
    HSR Layout after publish (slug change, redirect); S10 is published, then archived (410).
  - `--placement-fixtures`: P1–P3 Koramangala 2 BHK rentals (boost scopes `bengaluru`,
    `bengaluru-koramangala`); V1–V6 the pages viewed in UAT-159 with P1 on CONQUEST (V1 matches; V2 price,
    V3 bedrooms, V4 sale, V5 Pune, V6 P1's own seller do not); C1–C5 Koramangala 3 BHK comparables; A1 agent listing with RERA (the agency
    profile is set once `PATCH /auth/me/profile` exists, BE3-16); X1–X2 put the owner at < 3 live listings in
    Pune against ≥ 3 in Bengaluru.
  - `--lifecycle-jobs` signs in with `NIVAS_CONTRACT_ADMIN_EMAIL` / `_PASSWORD` and runs the listing expiry,
    plan expiry, order expiry and weekly digest triggers; 404 means the trigger has not landed yet. Dates are never
    written with SQL.
- `demo-billing.py` registers `e2e+demobilling-<runId>-seller@nivas.test`, archives the listings it created at the
  end (`--keep` leaves them) and appends the account and orders to `$NIVAS_RUN_DIR/test-data-left.jsonl` for
  `cleanup-test-data.py`. Its verified-badge check follows the catalogue: with no package granting the badge
  (BE2-07) paying must not make a listing verified.
- Tests: `python3 -m unittest scripts/contract/tests/test_seed_scripts.py` (an in-process fake API; never the
  shared stack).

## UAT stacks with round-1 data

On a stack migrated from round-1 data, before any UAT script: as ADMIN run
`POST /api/v1/admin/listings/snapshots/republish` (B1-W1-4, answers `{"republished": n}`) and
`POST /api/v1/admin/users/republish` (B3-W1-2, answers `{"published": n}`), wait for consumer lag 0 on
`nivas.listing.v1` and `nivas.user.v1`, then rebuild search (`docs/runbooks/launch-backfill.md` step 2). Without it,
lead and listing do not know pre-existing users (reveals of verified sellers are 403) and SEO ETags and search
cards miss round-2 fields. A fresh stack seeded with `seed-demo.py` needs neither.

## Redeploying the shared stack (`rc/`, release candidate)

Run only when the coordinator says so: the stack redeploy migrates the shared databases (Flyway) and the backfill
republishes every listing and user. Start with `--dry-run`, which prints every command and runs only read-only
checks (pid files, port owners, free memory, which vendors answer).

```sh
export NIVAS_RUN_DIR=<scratchpad>/run NIVAS_HEAVY_LOCK=<team>/heavy.lock
export NIVAS_CONTRACT_ADMIN_EMAIL=... NIVAS_CONTRACT_ADMIN_PASSWORD=...   # an ADMIN account (for the backfill)
scripts/rc/redeploy-shared-stack.sh --checkout <nivas checkout> --dry-run
scripts/rc/redeploy-shared-stack.sh --checkout <nivas checkout>
scripts/rc/redeploy-shared-web.sh --checkout <nivas-web checkout> --nivas <nivas checkout> --dry-run
scripts/rc/redeploy-shared-web.sh --checkout <nivas-web checkout> --nivas <nivas checkout> [--stop-pid <pid>]
```

Stack (`redeploy-shared-stack.sh`), steps `build stage backup stop start backfill verify` (`--only`, `--skip`):

1. **build**: `./mvnw -q -B -T 1 -DskipTests package` in the checkout with `MAVEN_OPTS=-Xmx1g`, under the heavy lock;
   refused when less than 2.5 GB is free (`--min-free-mb`). The jars are copied to
   `$NIVAS_RUN_DIR/releases/<sha>-<time>/` and the services run from there, so a later build in any checkout never
   rewrites a running jar. A checkout the stack is running from cannot be built (use another one, or `--skip build`).
2. **backup**: `pg_dumpall --clean --if-exists` of `nivas-postgres` to `$NIVAS_RUN_DIR/backups/pg-<time>.sql.gz`,
   written under `umask 077` (mode 600 from the first byte) before the old services stop and before any migration.
   A failed dump removes the partial file and ends the run with the stack still up. Each database is dumped as a
   consistent snapshot; a write in the seconds between the dump and the stop is not in it.
3. **stop**: only the pids in `$NIVAS_RUN_DIR/<svc>.pid`, and only after checking each is `java -jar <svc>…jar` and
   owns the service's port; TERM, then KILL after 30 s. A stale pid file with the port held by someone else stops
   the run before anything is changed. Old logs and pid files move to `prev-<time>/`.
4. **start**: the ten services one at a time (identity, otp, notification, listing, search, lead, engagement,
   monetization, analytics, gateway), each with `-Xmx384m`, waiting for its readiness
   (`/actuator/health/readiness`; the gateway's on management port 8180) before the next. Flyway migrates each
   service's database on start; the log's Flyway line is printed and a Flyway error fails the service. Memory is
   checked first: what is free plus what the old services hold must cover about 600 MB a service.
5. **backfill** (`docs/runbooks/launch-backfill.md`): sign in as `$NIVAS_CONTRACT_ADMIN_EMAIL`, listing snapshot
   republish, user republish, wait until consumer lag is 0 on `nivas.listing.v1` and `nivas.user.v1` (every group,
   `kafka-consumer-groups.sh` inside `nivas-kafka` with a 128 MB heap, up to 10 minutes), search rebuild, then
   `GET /api/v1/admin/index` must say `"rebuildRecommended": false`. Skipped when a service failed to start; rerun
   with `--only backfill,verify`.
6. **verify**: readiness of every service and the gateway's public `/actuator/health`.

`--services listing-service` redeploys only the named services (Maven `-am -pl`); verify still checks all ten.

Every service gets `infra/env/local-stack` (BE1-13, the same list `scripts/env.sh stack` exports, with
localhost for the container names) plus: `NIVAS_ENV=local`, the edge key (from that file, or
`$NIVAS_EDGE_TRUSTED_KEY`; at least 32 characters), `NIVAS_LOG_OTP_CODES=true`, `NIVAS_ALLOWED_ORIGINS` for
localhost 3000, 5173 and 3100–3110, the admin email added to `NIVAS_ADMIN_EMAILS`, and the vendor stubs: SMS
through the Exotel-shaped stub on 9119 (placeholder DLT ids for the five templates) and GA Measurement Protocol to
9129. Payments stay on the mock gateway of `local-stack` (`demo-billing.py` and the web demo use it);
`--payments razorpay-stub` points them at the Razorpay stub on 9109. The stubs are started from the checkout's
`scripts/stubs/all_stubs.py` on 127.0.0.1 (pid in `stubs.pid`) unless all three already answer. Mailpit and MinIO
are used only when they answer on localhost (SMTP 1025 and API 8025; 9000); otherwise email stays on the
in-process logging provider and photo uploads are off (DEC-40: the S3 fake is test code, not in any jar). Nothing
else from the caller's `NIVAS_*` reaches a service (the admin password never does); `--env NIVAS_X=…` adds a
setting. Secrets and admin addresses are printed as `<redacted>`.

Rolling back: stop the new services by their pids, restore the backup
(`gunzip -c pg-<time>.sql.gz | docker exec -i nivas-postgres psql -U nivas -d postgres`), then redeploy the
previous checkout with `--skip backfill`. The two newest releases are kept; older ones are deleted once nothing
runs from them.

Website (`redeploy-shared-web.sh`), steps `stage build stop start verify`: the checkout's committed HEAD is
exported (`git archive`) to `$NIVAS_RUN_DIR/web-releases/<sha>-<time>/` with `node_modules` hard-linked from the
checkout, built there (`next build`, 2 GB Node heap, heavy lock), and started with `next start -p 3000`
(768 MB heap) once the old server is stopped, so the old site serves throughout the build. Build and start get the
same environment: `NEXT_PUBLIC_SITE_URL=http://localhost:3000`, the gateway as `NEXT_PUBLIC_API_BASE_URL` and
`NIVAS_INTERNAL_API_BASE_URL`, `NIVAS_INTERNAL_API_KEY` = the backend's edge key, `NIVAS_ENV=local`,
`NIVAS_IMAGE_HOSTS=images.unsplash.com` (plus MinIO when it answers) and `NEXT_PUBLIC_PAID_PLANS` off unless
`--paid-plans on`. The old server is the pid in `web.pid`; when that file is stale the script names the process on
:3000 and stops it only when rerun with `--stop-pid <that pid>`. It then checks `/` answers 200 with
`X-Robots-Tag: noindex` and that `robots.txt` disallows everything. `--port` rehearses on another port.

Warm-up (DEC-111): each start writes a new random 64-hex `NIVAS_REVALIDATE_KEY` to
`$NIVAS_RUN_DIR/web-revalidate.key` (mode 600, with a 600 header file for curl, so the key is never printed or on a
command line) and gives it to `next start` only (fe1: not needed at build). After the checks above, verify calls
`POST /api/internal/revalidate` with `X-Nivas-Revalidate-Key` and waits until `/` links a city, i.e. is no longer
the DEC-46 (i) build shell; a non-2xx answer or a shell after 60 s fails the deploy. A release that has no
`src/app/api/internal/revalidate/route.*` yet (before fe1's endpoint) skips the warm-up with a note, and `/` then
fills on its first revalidation, about 5 minutes after start. Production does the same by hand (launch-ops OPS-8).

## Placement UAT (`uat/placements.py`, QA1-J)

```sh
python3 scripts/seed-demo.py --fixtures-only --placement-fixtures       # once per stack
python3 scripts/uat/placements.py [--base-url … --allow-remote] [--junit placements.xml] [--only UAT-143,UAT-144]
python3 scripts/uat/placements.py --read-only                            # gate rows only, nothing bought
```

- One row per UAT id on the DEC-12 paths (serve `GET /search/promoted`, counting
  `POST /analytics/promotion-events`, checkout `POST /checkout`); each failure names the UAT row and PL rule.
  UAT-141 (release gate) is computed from the run: a package on sale whose surface rows did not pass is reported
  with "take the surface out of `NIVAS_PLACEMENT_SURFACES_LIVE`".
- Buys BOOST_SEARCH for P1–P3 (the city's 3 slots), BOOST_LOCALITY up to the Koramangala capacity,
  SEARCH_SPOTLIGHT and CONQUEST for P1, ALERT_SPONSOR when on sale; pays through the signed mock webhook or the
  Razorpay stub (`--razorpay-stub`). UAT-170 moves P3's boost to a `UAT qa1-<run>` listing, which UAT-142.close
  then closes (UAT-171 reads its release and credit note). UAT-238 runs last whatever failed: ADMIN cancels every
  placement the run bought, archives the run's listings and compares free slots with the snapshot taken first.
- Needs: the fixture manifest (`--fixtures`), ADMIN credentials for UAT-167/238, `--surfaces-live` and
  `--email-enabled` matching the stack (UAT-139). Rows waiting on an open item are in `uat/placements-pending.json`.
  UAT-164 (alert negatives) and UAT-168 (ineligible days, needs a backdating trigger) report NOTRUN with the
  reason.

## Vendor UAT (`uat/vendors.py`, QA1-K)

```sh
python3 scripts/stubs/all_stubs.py &                     # Razorpay 9109, SMS 9119, GA MP 9129
python3 scripts/uat/vendors.py --email smtp --mailpit http://localhost:8025 --ga-mp on --artifacts run/vendors
python3 scripts/uat/vendors.py --email off --only UAT-173 --notification-url http://localhost:8087
python3 scripts/uat/vendors.py --service-jar services/monetization-service/target/monetization-service-0.1.0-SNAPSHOT.jar --only UAT-182
```

- Isolated stack only (it switches stub modes and reads Mailpit). The flags describe the stack's configuration;
  a row needing another configuration is NOTRUN with the reason. Rows: SMTP mail content and headers (UAT-172),
  email off by default (173), instant alert, digest and unsubscribe (196–198), lifecycle mail copy (227), no
  seeker phone in mail (229), SMS through the stub and honest failure (175, 176), Razorpay stub webhooks, expiry,
  retry, cancel, refund (179–181), GA MP purchase (235), presigned uploads (187), production refusing mock vendors
  (182, starts the jar on free private ports and stops only that process).
- Accounts `e2e+qa1uat-<run>-<role>@nivas.test` with fake phones `+91 90000 001xx`; listings `UAT qa1-<run> …`
  archived by the teardown row; leftovers go to the manifest. `--artifacts` keeps the Mailpit messages read and
  the stubs' request logs. Waiting rows are in `uat/vendors-pending.json`.
- UAT-235 needs monetization with `NIVAS_GA_MP_ENABLED=true`, `NIVAS_GA_MEASUREMENT_ID`, `NIVAS_GA_API_SECRET` and
  `NIVAS_GA_MP_BASE_URL` at the GA stub (DEC-89). Every UAT checkout sends `analytics.gaClientId`; the row waits up
  to 30 s for the 10 s poller and expects one `purchase` for the paid order carrying that client id.
- Billing notices go out on IN_APP and EMAIL (`<key>:email`): count per channel when checking one notice per
  receipt or refund. Admin placement cancels send `{"reason": …}` (B2-W2-6).

## SSR load and rate-limit check (`ssr-load.mjs`, QA1-F)

```sh
node scripts/ssr-load.mjs --web http://localhost:3110 --api http://localhost:8080 --expect no-limit   # gate
node scripts/ssr-load.mjs --web http://localhost:3111 --expect limited     # a web build without NIVAS_EDGE_KEY
node scripts/ssr-load.mjs --api-direct --edge-key "$NIVAS_EDGE_TRUSTED_KEY" --rate 900 --duration 60
node scripts/ssr-load.mjs --plan                                           # print the URL manifest
node scripts/ssr-load.mjs --self-test                                      # no stack needed
```

- Node 20+, no installs. Crawls the sitemap URLs (rewritten onto `--web`), the city, locality and by-owner
  landings (they fetch promoted placements) and listing details (the similar rail), paced at `--rate` renders a
  minute (600) for `--duration` seconds, while timing `GET /api/v1/search/promoted` on `--api`.
- Gate (exit criterion 6): with the edge key in the web build, 0 × 429 and 0 × 503, page p95 < 1 s, serve p95
  < 100 ms; without it, 429 (or the page's 503) appear. `--json` keeps the figures; exit 1 when the gate is missed.
- Run the gate on your own `next start` port and stack, not on the shared demo stack (light looks only there,
  `--rate 60` or less), and not while the host is short of memory. GET only; production and remote hosts refused
  (`--allow-remote` for staging).

## Trust, account and seeker UAT (`uat/trust.py`, QA1-L)

```sh
python3 scripts/stubs/all_stubs.py &                     # the stack sends SMS through the stub on 9119
python3 scripts/uat/trust.py --sms-stub http://127.0.0.1:9119 --mailpit http://localhost:8025 --lead-otp on
python3 scripts/uat/trust.py --read-only                 # seeker read rows only: no account, no listing
python3 scripts/uat/trust.py --only UAT-212,UAT-215 --junit trust.xml
```

- API half of the rows for reports and auto-hide (UAT-212), admin access (214), takedown and restore (215),
  moderation queues (216), publish checks (217, 218), private address (219), agent RERA (223), verified enquiries
  (220, 221), account email, password, phone and deletion (224–226), notification preferences (228), GST invoices
  (230), seeker relaxations, by-owner, not-yet city, trending (199, 200, 203, 209, 210); and the P2-in rows
  UAT-240…246 proposed in `uat/proposed-rows.md` (not yet in uat-plan.md); UAT-239 is the DEC-64 unverified-seller row. The web half is qa2's.
- Isolated stack only for the write rows. Flags describe the stack (`--lead-otp`, `--rera-states`, `--email`,
  `--whatsapp`, `--trending-min-listings`); phone codes are read from the SMS stub (only codes newer than the
  request), so rows needing one are NOTRUN without `--sms-stub`. Fake phones `+91 90000 001[20-99]`; ADMIN rows use
  `NIVAS_CONTRACT_ADMIN_EMAIL`/`_PASSWORD`. Waiting rows are in `uat/trust-pending.json`.

## Contract ITs (`*ContractIT.java`, QA1-E)

Launch-contract integration tests live next to each service's own ITs
(`services/<svc>/src/test/java/com/nivas/contract/*ContractIT.java`, gateway in `com.nivas.gateway.contract`) and
run with every `./mvnw verify`. Tests that wait on an open item are listed in `contract/it-pending.properties`
(`Class.method = BE1-10 | owner=be1 | priority=P1[ | note]`, or `Class.* = …`): a listed test that fails is reported
as skipped with `PENDING … waiting on <value>: <first failure line>`; one that passes fails the build with `FIXED …
delete its line` (DEC-75 a). `-Dnivas.pending.strict=true` (or `NIVAS_PENDING_STRICT=true`) also fails the pending
ones, for release candidates (DEC-33). Delete a line in the change that lands the item; never add one to hide a
regression.

### Pending lines (DEC-75)

Every pending list (`contract/pending.json`, `contract/smoke-pending.json`, `contract/it-pending.properties`,
`uat/*-pending.json`) names, for each check, one or more open items by id, the lane that fixes them and a
priority. In JSON: `"check.id": { "ticket": "BE2-20", "owner": "be2", "priority": "P1", "note": "…" }` (several
ids comma-separated); in the properties file the same after `=`, separated by `|`.
- Allowed ids: an unmerged backlog ticket (`BE1-10`, `QA1-D`), an open review finding (`B1-W1-3`, `Q1-W1-2`,
  `W1-FE1-1`) or a defect filed in `TEAM/requests/qa1-to-<lane>.md` (`W2-QA1-BE1-2`). Never a decision (`DEC-64`)
  or free text. The owner must own one of the ids; priority is P0, P1 or P2 (test-strategy 6.2; BLOCKING or S1
  is P0, fixed in the wave it is filed).
- At each wave integration qa1 deletes the backend lines whose item merged; a check that still fails gets a new
  filed defect, unless it passed before on the target branch: then it is a regression and is never listed.
- Lines describe the integration branch: against a stack built from an older commit (the shared stack) checks
  whose item has merged since fail until that stack is redeployed.
- Every run prints its pending list (id, item, owner, priority, first failure line).
  `python3 -m unittest discover -s scripts/contract/tests` (`test_pending_lines.py`) fails on a line without an
  allowed id, an owner or a priority, or that names no real check or test.

```sh
./mvnw -q -pl services/search-service -am verify -Dit.test=SearchContractIT   # one IT
grep -h 'PENDING\|FIXED' services/*/target/failsafe-reports/TEST-*ContractIT.xml   # what is waiting
```
