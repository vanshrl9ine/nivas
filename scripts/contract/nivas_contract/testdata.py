"""Shared rules for scripts that write to a stack: where they may run, and what they leave behind.

Used by smoke-api.py, seed-demo.py, demo-billing.py and cleanup-test-data.py (test-strategy §3, QA1-C/QA1-D).
Standard library only.
"""
from __future__ import annotations

import json
import os
import sys
import tempfile
import urllib.parse
from datetime import datetime, timezone
from pathlib import Path

LOCAL_HOSTS = {"localhost", "127.0.0.1", "::1"}


def is_production(base_url: str) -> bool:
    prod = (os.environ.get("NIVAS_PROD_HOST") or "").strip().lower()
    if not prod:
        return False
    host = (urllib.parse.urlparse(base_url).hostname or "").lower()
    return host == prod or host.endswith("." + prod) or prod in base_url.lower()


def target_refusal(base_url: str, allow_remote: bool) -> str | None:
    """Why a writing script must not run against base_url, or None. Checked before any request."""
    parsed = urllib.parse.urlparse(base_url)
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        return f"{base_url!r} is not an http(s) URL"
    if is_production(base_url):
        return f"{parsed.hostname} is the production host ($NIVAS_PROD_HOST); demo and test data never go there"
    if parsed.hostname not in LOCAL_HOSTS and not allow_remote:
        return f"{parsed.hostname} is not local: pass --allow-remote to write to a shared or staging stack"
    return None


def refuse_unsafe_target(base_url: str, allow_remote: bool, what: str = "this script") -> None:
    why = target_refusal(base_url, allow_remote)
    if why:
        sys.exit(f"refusing to run {what} against {base_url}: {why}")


def run_dir() -> Path:
    return Path(os.environ.get("NIVAS_RUN_DIR") or Path(tempfile.gettempdir()) / "nivas-run")


def leftover_manifest() -> Path:
    """Where runs record what they could not clean, for cleanup-test-data.py. Addresses and ids only."""
    return run_dir() / "test-data-left.jsonl"


def record_leftovers(run_id: str, base_url: str, script: str, items: list[dict]) -> Path | None:
    if not items:
        return None
    path = leftover_manifest()
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("a", encoding="utf-8") as f:
            f.write(json.dumps({"runId": run_id, "baseUrl": base_url.rstrip("/"), "script": script,
                                "at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
                                "items": items}) + "\n")
        return path
    except OSError as e:
        print(f"could not record leftovers in {path}: {e}", file=sys.stderr)
        return None
