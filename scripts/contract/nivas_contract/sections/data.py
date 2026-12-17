"""One consistent fictional data set shared by every fixture file.

Listings, places and accounts here are invented. Refs follow the §3.0.1 alphabet
(no i, l, o, u). The mock API (qa2) serves these; the states it needs (QA2-B)
are all present: LIVE (owner, PRIVATE address), agent with PUBLIC address and
RERA, a ``</script>`` title, an OFFICE listing, GONE (rented), unknown, a takeover
city (Mumbai), a thin locality (Hebbal, 2 live), a registry city with no
listings (Jaipur), and the alias city (bangalore -> bengaluru).
"""

from __future__ import annotations

from ..slugs import listing_slug
from .common import summary

CITIES = [
    # slug, name, state, lat, lon, pincode prefixes, live listings (rent, sale)
    ("bengaluru", "Bengaluru", "Karnataka", 12.97, 77.59, ["560", "561", "562"]),
    ("chennai", "Chennai", "Tamil Nadu", 13.08, 80.27, ["600", "601", "602", "603"]),
    ("delhi", "Delhi", "Delhi", 28.61, 77.21, ["110"]),
    ("gurugram", "Gurugram", "Haryana", 28.46, 77.03, ["122"]),
    ("hyderabad", "Hyderabad", "Telangana", 17.39, 78.49, ["500", "501", "502"]),
    ("jaipur", "Jaipur", "Rajasthan", 26.91, 75.79, ["302", "303"]),
    ("mumbai", "Mumbai", "Maharashtra", 19.08, 72.88, ["400", "401"]),
    ("noida", "Noida", "Uttar Pradesh", 28.54, 77.39, ["201"]),
    ("pune", "Pune", "Maharashtra", 18.52, 73.86, ["411", "412"]),
]
EMPTY_CITY = "jaipur"
TAKEOVER_CITY = "mumbai"
ALIASES = {"bangalore": "bengaluru", "gurgaon": "gurugram", "bombay": "mumbai", "madras": "chennai",
           "new-delhi": "delhi"}

LOCALITIES = [
    # global slug, url slug, name, city slug, lat, lon
    ("bengaluru-koramangala", "koramangala", "Koramangala", "bengaluru", 12.935, 77.625),
    ("bengaluru-hsr-layout", "hsr-layout", "HSR Layout", "bengaluru", 12.912, 77.638),
    ("bengaluru-hebbal", "hebbal", "Hebbal", "bengaluru", 13.036, 77.597),
    ("bengaluru-indiranagar", "indiranagar", "Indiranagar", "bengaluru", 12.978, 77.641),
    ("mumbai-bandra-west", "bandra-west", "Bandra West", "mumbai", 19.06, 72.836),
    ("pune-baner", "baner", "Baner", "pune", 18.559, 73.786),
]
THIN_LOCALITY = "bengaluru-hebbal"


def city(slug):
    return next(c for c in CITIES if c[0] == slug)


def locality(slug):
    return next(l for l in LOCALITIES if l[0] == slug)


def _id(n: int) -> str:
    return f"5f1e0000-0000-4000-8000-{n:012d}"


PLACEMENT_IDS = {k: f"7a110000-0000-4000-8000-{n:012d}" for k, n in
                 [("P1", 1), ("P2", 2), ("P3", 3), ("P4", 4), ("R1", 5), ("R2", 6), ("A1", 7), ("T1", 8)]}
ORDER_IDS = {k: f"0bde0000-0000-4000-8000-{n:012d}" for k, n in
             [("PAID", 1), ("PENDING", 2), ("FAILED", 3), ("EXPIRED", 4), ("CANCELLED", 5), ("REFUNDED", 6)]}
USER_IDS = {"seeker": "5ee40000-0000-4000-8000-000000000001", "owner": "0a4e0000-0000-4000-8000-000000000001",
            "agent": "a6e40000-0000-4000-8000-000000000001", "admin": "ad410000-0000-4000-8000-000000000001",
            "owner2": "0a4e0000-0000-4000-8000-000000000002"}

# key: (id, ref, title, city, locality, seller, listingType, propertyType, bedrooms, price, carpet, extra)
LISTINGS = {
    "LIVE": (
        "19574e64-c30e-413e-8464-0b9e785fc5af", "k7m2x9qa", "Sunlit 3 BHK near the metro in Koramangala",
        "bengaluru", "bengaluru-koramangala", "OWNER", "SALE", "INDEPENDENT_HOUSE", 3, 15400000, 1314, {}),
    "RENT2": (
        _id(2), "p2rnt7km", "Bright 2 BHK with a balcony in Koramangala", "bengaluru", "bengaluru-koramangala",
        "OWNER", "RENT", "APARTMENT", 2, 63500, 900, {}),
    "AGENT": (
        _id(3), "a9entp4b", "Corner 2 BHK close to HSR BDA complex", "bengaluru", "bengaluru-hsr-layout",
        "AGENT", "RENT", "APARTMENT", 2, 48000, 980, {}),
    "SCRIPT": (
        _id(4), "x5scr1pt", "Cosy 1 BHK </script><script>alert(1)</script> in Hebbal", "bengaluru",
        "bengaluru-hebbal", "OWNER", "RENT", "APARTMENT", 1, 26000, 520, {}),
    "OFFICE": (
        _id(5), "0ff1cesp", "Furnished office floor on 80 Feet Road", "bengaluru", "bengaluru-koramangala",
        "AGENT", "RENT", "OFFICE", None, 180000, 2400, {}),
    "GONE": (
        _id(6), "g0nerntd", "Quiet 2 BHK near Koramangala 4th Block", "bengaluru", "bengaluru-koramangala",
        "OWNER", "RENT", "APARTMENT", 2, 52000, 880, {}),
    "TAKEOVER": (
        _id(7), "mb3hkt0v", "Sea-facing 3 BHK in Bandra West", "mumbai", "mumbai-bandra-west", "OWNER", "RENT",
        "APARTMENT", 3, 210000, 1450, {}),
    "P2": (
        _id(8), "q7rnt2kb", "Airy 2 BHK on a quiet street in Koramangala", "bengaluru", "bengaluru-koramangala",
        "OWNER", "RENT", "APARTMENT", 2, 42000, 850, {}),
    "P3": (
        _id(9), "w4rnt9hs", "Neat 2 BHK near Koramangala water tank", "bengaluru", "bengaluru-koramangala",
        "OWNER", "RENT", "APARTMENT", 2, 44000, 860, {}),
    "P4": (
        _id(10), "z8rntsdb", "Garden-facing 2 BHK in Koramangala 6th Block", "bengaluru", "bengaluru-koramangala",
        "OWNER", "RENT", "APARTMENT", 2, 40000, 830, {}),
    "HEBBAL2": (
        _id(11), "h3bba12x", "Lake-view 2 BHK villa in Hebbal", "bengaluru", "bengaluru-hebbal", "OWNER", "RENT",
        "VILLA", 2, 91500, 1070, {}),
    "R1": (
        _id(12), "r1mrntkv", "Bright 2 BHK near Koramangala metro", "bengaluru", "bengaluru-koramangala",
        "OWNER", "RENT", "APARTMENT", 2, 58000, 900, {}),
}


def listing(key):
    return LISTINGS[key]


def summary_of(key, **extra) -> dict:
    lid, ref, title, cslug, lslug, seller, lt, pt, bhk, price, carpet, more = LISTINGS[key]
    c = city(cslug)
    loc = locality(lslug) if lslug else None
    return summary(lid, ref, title, cslug, c[1], lslug, loc[1] if loc else None, loc[2] if loc else None, seller,
                   lt, pt, bhk, price, carpet=carpet, cover=f"https://img.nivas.example/m/{ref}/640.jpg",
                   **{**more, **extra})


def slug_of(key) -> str:
    _, _, _, cslug, lslug, _, lt, pt, bhk, *_ = LISTINGS[key]
    return listing_slug(pt, lt, bhk, locality(lslug)[1] if lslug else None, cslug)
