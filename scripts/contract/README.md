# API contract checks and shared fixtures

Backlog §3 as code (QA1-B covers §3.1–3.9, QA1-H covers §3.10–3.17). Python 3 standard library only.

| Path | What it is |
|---|---|
| `run.py` | command line: validate fixtures, run live checks, rebuild or export fixtures |
| `nivas_contract/sections/s3*.py` | one module per contract section: response shapes, fixtures, live checks |
| `nivas_contract/sections/data.py` | the invented data set every fixture uses (cities, localities, listings, ids) |
| `fixtures/3.*.json` | generated fixtures, the files qa2's mock API serves unchanged |
| `pending.json` | live checks whose ticket has not merged yet, with the ticket they wait on |
| `fixture_server.py` | reference server that answers from the fixtures (and behaves like the gateway) |
| `tests/test_contract.py` | self-tests: fixtures valid and current, mutation tests, tokens, oracles, mock run |

## Commands

```sh
python3 scripts/contract/run.py                          # validate fixtures (no network); exit 1 if any is broken
python3 scripts/contract/run.py --base-url http://localhost:8080          # live checks, read-only
python3 scripts/contract/run.py --base-url http://localhost:8080 --only 3.4 --only 3.10
python3 scripts/contract/run.py --base-url http://localhost:8080 --write  # also checks that create data
python3 scripts/contract/run.py --base-url http://127.0.0.1:<port> --fixture-refs --edge-key any  # a fixture mock
python3 scripts/contract/run.py --build-fixtures         # after editing a section module
python3 scripts/contract/run.py --export /tmp/nivas-fixtures.json   # everything in one bundle
python3 -m unittest discover -s scripts/contract/tests   # self-tests (about a second)
```

Results: `PASS`, `FAIL`, `PENDING` (failed, but listed in `pending.json`), `FIXED` (listed but passes: delete the
line), `NOTRUN` (needs `--write`, credentials, `--gone-ref` or `--edge-key`). The run fails only on `FAIL`;
`--strict` also fails on `PENDING`, `FIXED` and `NOTRUN` (release candidate). `--junit FILE` writes a report.

Accounts: against `localhost` the checks sign in with the demo accounts; anywhere else set
`NIVAS_CONTRACT_<ROLE>_EMAIL` and `_PASSWORD` (roles `seeker`, `owner`, `agent`, `admin`). `--write` is refused
for a non-local host unless `--allow-remote`, and always for `NIVAS_PROD_HOST`. Data the checks create is
prefixed `qa1-`.

## Pending workflow

A check for a contract that has not merged is listed in `pending.json` as `"check id": "ticket"`. When the
ticket merges, the check reports `FIXED`: delete its line in the same change. Never add a line to hide a
regression. `run.py` (no arguments) fails if a line names no check.

## Fixture format (formatVersion 1)

```json
{"formatVersion": 1, "section": "3.10", "title": "...", "ticket": "QA1-H", "generatedBy": "...",
 "fixtures": {
   "<id>": {
     "shape": "PromotedServe | problem:<code>:<status> | NoBody | ...",
     "request": {"method": "GET", "path": "/api/v1/...", "query": {}, "absent": ["param"], "body": {},
                 "headers": {"If-None-Match": "..."}, "auth": "U | S | owner | A | service | edge"},
     "response": {"status": 200, "headers": {"Cache-Control": "..."}, "body": {}},
     "scenario": "<id>", "state": "GONE", "private": true, "requestShape": "...", "notes": "..."}},
 "examples": {}}
```

* `auth`: absent = anonymous; `U` any signed-in account; `S` a seller (owner or agent); `owner` the owner of
  the resource; `A` admin; `service` the internal service token; `edge` the `X-Nivas-Edge-Key` header.
* `absent`: query parameters that must not be sent for the fixture to match (e.g. the "city is required" error).
* `scenario`: two fixtures with the same request are told apart by server state (rate limited, sold out). The
  first 2xx one (else the first) is the default; the others get `scenario: <their id>` and are served only on
  request. Validation fails if two fixtures share a request and neither has a scenario.
* `private`: the body holds the caller's own personal data; every other public fixture must pass the PII scan.
* Every signed token in a fixture is minted with the dev secret of its purpose (`nivas_contract/tokens.py`) and
  must verify. `examples.tokens` in `3.10-placements.json` lists valid, expired, forged, wrong-secret and
  wrong-purpose promotion tokens.

### How a mock picks a fixture

`fixture_server.py` is the reference; its docstring is the full rule set. In short: same method and path; the
caller's role must satisfy `auth` (401 anonymous, 403 `forbidden` otherwise); `X-Nivas-Fixture: <id>` forces a
fixture (that is how scenarios are reached); `If-None-Match` must match when named; an invalid, expired or
wrong-purpose `v1.` token in the query or body selects the `invalid_token` fixture; every fixture query
parameter must equal the request's and the most specific fixture wins; then the request body (its
`requestShape`, then the most shared top-level values). `/internal/**` is 404 and every response carries
`X-Robots-Tag: noindex`, as at the gateway. Sign-in hands out `fixture.<role>` tokens, the role taken from the
email's local part.

```sh
python3 scripts/contract/fixture_server.py &        # prints "serving fixtures on http://127.0.0.1:<port>"
python3 scripts/contract/run.py --base-url http://127.0.0.1:<port> --fixture-refs --edge-key any --write
```

Every check passes (or is `FIXED`) against it; `3.5.reveal-unverified-phone` is `NOTRUN` because the
fixture accounts have verified phones. qa2's mock should reach the same result.

## Signed tokens (dev)

`v1.<base64url(payload)>.<base64url(HMAC-SHA256(secret, "v1." + base64url(payload)))>`, no padding. The
secret comes from the purpose's environment variable, else its `export` in `scripts/env.sh`, else the dev
default in `tokens.py` (all contain `dev-only`). `run.py --mint-promo` prints a fresh promotion token.
