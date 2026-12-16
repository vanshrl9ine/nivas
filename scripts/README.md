# Scripts

Python 3 standard library only unless noted. Run from the repository root.

| Script | What it does | Writes data? |
|---|---|---|
| `smoke-api.py` | API smoke test of a deployed stack (test-strategy §2.3, QA1-A) | only with `--write` |
| `contract/run.py` | API contract checks and the shared fixtures for qa2's mock (backlog §3; see `contract/README.md`) | only with `--write` |
| `stubs/*.py` | Razorpay, SMS and GA Measurement Protocol stub servers on 9109/9119/9129 (see `stubs/README.md`) | no |
| `cleanup-test-data.py` | lists test data on a shared stack (dry run); `--apply` only with DEC-07 approval (runbook `docs/runbooks/test-data-cleanup.md`, QA1-C) | only with `--apply` |
| `seed-demo.py` | seeds the demo accounts and listings (local, CI, staging only; never production) | yes |
| `demo-billing.py` | walks the paid-plan journey end to end against the mock gateway | yes |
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
- Lines: `PASS`, `FAIL`, `WARN` (the test-data guard outside `--rc`), `PENDING` (waiting on a ticket listed in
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

## Contract ITs (`*ContractIT.java`, QA1-E)

Launch-contract integration tests live next to each service's own ITs
(`services/<svc>/src/test/java/com/nivas/contract/*ContractIT.java`, gateway in `com.nivas.gateway.contract`) and
run with every `./mvnw verify`. Tests that wait on an unmerged ticket are listed in
`contract/it-pending.properties` (`Class.method = ticket`, or `Class.* = ticket`): a listed test that fails is
reported as skipped with `PENDING … waiting on <ticket>: <first failure line>`; one that passes prints `FIXED … delete
its line`. `-Dnivas.pending.strict=true` (or `NIVAS_PENDING_STRICT=true`) fails both, for release candidates
(DEC-33). Delete a line in the change that lands the feature; never add one to hide a regression.
`python3 -m unittest discover -s scripts/contract/tests` checks that every line names a real test and a ticket.

```sh
./mvnw -q -pl services/search-service -am verify -Dit.test=SearchContractIT   # one IT
grep -h 'PENDING\|FIXED' services/*/target/failsafe-reports/TEST-*ContractIT.xml   # what is waiting
```
