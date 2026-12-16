"""The listing slug rule from backlog §3.2 (BE1-02), as an independent oracle.

``{bhk}-bhk-{type}-for-{rent|sale}-in-{localityUrlSlug}-{citySlug}``; studio and
plot have no bhk; no locality -> ``...-in-{citySlug}``; bedrooms null or 0 on a
non-studio omits the bhk prefix; at most 80 characters, cut at a hyphen.
"""

from __future__ import annotations

TYPE_WORDS = {
    "APARTMENT": "apartment",
    "INDEPENDENT_HOUSE": "independent-house",
    "VILLA": "villa",
    "PENTHOUSE": "penthouse",
    "STUDIO": "studio-apartment",
    "PLOT": "residential-plot",
    "OFFICE": "office-space",
    "SHOP": "shop",
}
NO_BHK = {"STUDIO", "PLOT", "OFFICE", "SHOP"}  # DEC-23: no bhk prefix for these, whatever bedrooms says
MAX_LEN = 80


def listing_slug(property_type: str, listing_type: str, bedrooms: int | None,
                 locality_url_slug: str | None, city_slug: str) -> str:
    parts = []
    if property_type not in NO_BHK and bedrooms:
        parts.append(f"{int(bedrooms)}-bhk")
    parts.append(TYPE_WORDS.get(property_type, "property"))
    parts.append("for-rent" if listing_type == "RENT" else "for-sale")
    parts.append("in")
    if locality_url_slug:
        parts.append(locality_url_slug)
    parts.append(city_slug)
    s = "-".join(parts)
    if len(s) > MAX_LEN:
        cut = s[: MAX_LEN + 1]
        s = cut[: cut.rfind("-")]
    return s.strip("-")
