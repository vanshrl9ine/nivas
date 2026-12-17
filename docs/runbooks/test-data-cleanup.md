# Runbook: removing test data from a shared stack (QA1-C)

Applies to the shared demo stack, staging and the UAT environment. **Production starts from a fresh database
(DEC-07) and is never cleaned with this script.**

## When

- Dry run: any time; it only reads (`GET` requests).
- Apply: **once, at the start of the release-candidate cycle, after the tech director approves** (DEC-07), and
  again only with a new approval.

## 1. Dry run (read-only)

```sh
python3 scripts/cleanup-test-data.py --base-url http://localhost:8080 --json plan.json
```

It prints:

- **Live listings** whose title matches `^(QA |E2E |UAT|Webfix|Maximizer QA|Alert QA|qa1-)` or whose city is a test
  city (`qatown*`, `qacity*`, `qaother*`) or not a launch city. On 2026-12-16 it listed the 13 listings of
  test-strategy §3.3, including `e23ce6a2` "Webfix field errors check listing".
- **What automated runs recorded as not cleaned**, from `$NIVAS_RUN_DIR/test-data-left.jsonl` (default
  `<tmp>/nivas-run/`; `--manifest` to read another file). `scripts/smoke-api.py --write` appends one line per run
  (accounts it could not delete, its order). The file holds e-mail addresses of test accounts and ids only, no
  passwords or tokens.
- **Account patterns** for step 4 (identity has no list API): `e2e+*@nivas.test`, `qa*@example.com`,
  `webfix*@example.com`, `qaweb*@example.com`, `uat*@example.com`, `pm*@example.com`, `adm*@ex.com`,
  `seller-*@nivas.demo`, phone-only accounts from QA runs. Keep `owner@`, `agent@`, `seeker@nivas.demo`.

Not visible to the script: DRAFT and PENDING_REVIEW listings. List them per owner (`GET /properties/mine`) or
from the ADMIN moderation queue once BE1-15 is on the stack.

Attach the plan (`plan.json`) to the approval request.

## 2. Prerequisites for apply

- An ADMIN account (BE3-01: put its address in `NIVAS_ADMIN_EMAILS` on identity-service; verify the email through
  the password-reset link, see `requests/be3-to-qa1.md`), exported as `NIVAS_CONTRACT_ADMIN_EMAIL` /
  `NIVAS_CONTRACT_ADMIN_PASSWORD`. Remove the address again after the run.
- For a non-local stack: `--allow-remote`. The script refuses any URL matching `$NIVAS_PROD_HOST`.

## 3. Apply (approved runs only)

```sh
python3 scripts/cleanup-test-data.py --base-url <stack> --allow-remote --apply \
  --approved "tech director, <date>"
```

- Archives every listed listing as ADMIN through `DELETE /properties/{id}?reason=TEST_DATA` (the domain path:
  the `ListingSnapshot` events remove it from search, engagement, lead and monetization replicas, and BE2-04
  releases any placement it held).
- Cancels recorded orders that are still PENDING (`POST /orders/{id}/cancel`); paid orders stay (they are the
  test account's history and hold no slot once the listing is archived).
- Exit 1 if any step failed; re-running is safe (archived listings answer 404/410 and are skipped).

## 4. Accounts (ops step)

Until BE3-04's `POST /api/v1/admin/users/{id}/deactivate` is on the stack, the accounts matching the patterns are
disabled and anonymised by an ops SQL script in the identity database (`email`, `phone`, `full_name` scrubbed,
password unusable), and the `UserChanged` outbox event carries it to the other services. This is a data-handling
step and needs the tech director's approval (test-strategy §3.3). Once BE3-04 is deployed, deactivate through
the admin endpoint instead.

## 5. Placements, mail and stub logs

- `GET /search/promoted` for every UAT scope must return no `uat-`/`e2e+` listing; `GET /orders/{id}` for every
  recorded order must show no LIVE placement (UAT-238). A placement still LIVE is cancelled with
  `POST /api/v1/admin/placements/{id}/cancel` (BE2-04).
- Mailpit (local and UAT stacks): `curl -X DELETE http://<host>:8025/api/v1/messages`.
- Stub logs (`scripts/stubs/`): delete `$NIVAS_RUN_DIR/stubs/*.log`.
- After a full clean, move `test-data-left.jsonl` aside (`mv … test-data-left.<date>.jsonl`) so the next dry run
  starts empty.

## 6. Verify

- `python3 scripts/smoke-api.py --base-url <stack> --rc --only smoke.data` → PASS (no test title, no test city).
- `GET /search?q=Webfix` and `GET /search?q=QA%20Bright` → `totalElements` 0; `/home/bengaluru` and
  `/home/mumbai` show no test titles; `/places/cities` has no test city.
- UAT-018 passes. If a city spelling persists in the index, run `POST /api/v1/admin/index/rebuild` (ADMIN).
- Re-run `scripts/demo-billing.py` so Mumbai keeps a correct takeover for the UAT.
