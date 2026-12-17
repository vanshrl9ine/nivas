"""Every backlog §3 section with fixtures and live checks, in contract order."""

from __future__ import annotations

from . import (s31_places, s32_listings, s34_search, s35_leads, s37_identity, s310_placements, s312_discovery,
               s313_listing_ops, s314_money, s315_engagement, s317_messaging)

MODULES = [s31_places, s32_listings, s34_search, s35_leads, s37_identity, s310_placements, s312_discovery,
           s313_listing_ops, s314_money, s315_engagement, s317_messaging]

# QA1-B covers §3.1-3.9, QA1-H covers §3.10-3.17 (§3.9 web routes are asserted by qa2).
TICKET = {m.__name__.rsplit(".", 1)[1]: ("QA1-B" if m.SECTION in ("3.1", "3.2", "3.4", "3.5", "3.7") else "QA1-H")
          for m in MODULES}


def all_checks():
    out = []
    for m in MODULES:
        out.extend(m.CHECKS)
    ids = [c.id for c in out]
    dupes = {i for i in ids if ids.count(i) > 1}
    if dupes:
        raise RuntimeError(f"duplicate check ids: {sorted(dupes)}")
    return out
