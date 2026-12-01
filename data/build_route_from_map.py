"""One-off: builds data/route.geojson + data/stops.csv for Lyceum -> Batangas City Grand Terminal.

Stop names and order are read off the blue "Alangilan" line of the unofficial Batangas City jeepney line map
(data/505112931_*.jpg, a schematic with no coordinates). Coordinates come from OpenStreetMap (Nominatim) and the
road path from the public OSRM router. Every stop stays verified=false.
Usage: python data/build_route_from_map.py
"""
import csv
import json
import math
import time
import urllib.parse
from pathlib import Path

from fetch_route import HERE, get, planar, point_at

# (stop name, Nominatim query | (lat, lon) override | None = placed on the route between its neighbours)
STOPS = [
    ("Lyceum", "Lyceum of the Philippines University Batangas"),
    ("Batangas Medical", "Batangas Medical Center Batangas City"),
    ("Don Ramos", "Don Ramos Batangas City"),
    ("SSS Batangas", None),  # not found in OSM: midway between De Joya Compound and Don Ramos
    ("De Joya Compound", "De Joya Compound Batangas City"),
    ("Water District Alangilan", (13.7880832, 121.0693242)),  # two OSM hits; this one is on National Highway 4
    ("SM Hypermarket", "SM Hypermarket Batangas City"),
    ("Balagtas Rotonda", "Balagtas Rotonda Batangas City"),
    ("Batangas City Grand Terminal", "Batangas City Grand Terminal"),
]
# Only these are forced waypoints; the others sit on side streets in OSM, so routing through them adds spurs.
# They are snapped onto the route instead.
VIA = {"Lyceum", "SM Hypermarket", "Balagtas Rotonda", "Batangas City Grand Terminal"}
MAX_DETOUR = 2.5  # route length / straight-line sum of consecutive waypoints


def geocode(q):
    res = get("https://nominatim.openstreetmap.org/search?" + urllib.parse.urlencode({"q": q, "format": "json", "limit": 1}))
    time.sleep(1.1)  # Nominatim usage policy: max 1 req/s
    if not res:
        raise SystemExit(f"geocode failed for {q!r}")
    print(f"geocoded {q!r} -> {res[0]['lat']},{res[0]['lon']} ({res[0]['display_name'][:80]})")
    return float(res[0]["lat"]), float(res[0]["lon"])


def along(coords, lat, lon):
    """(metres along the route, metres from the route) of the closest point on the polyline."""
    xy = planar(coords + [[lon, lat]])
    px, py = xy[-1]
    best = (float("inf"), 0.0)
    cum = 0.0
    for (x1, y1), (x2, y2) in zip(xy[:len(coords) - 1], xy[1:len(coords)]):
        dx, dy = x2 - x1, y2 - y1
        seg = math.hypot(dx, dy)
        t = 0.0 if seg == 0 else max(0.0, min(1.0, ((px - x1) * dx + (py - y1) * dy) / seg ** 2))
        d = math.hypot(px - (x1 + t * dx), py - (y1 + t * dy))
        if d < best[0]:
            best = (d, cum + t * seg)
        cum += seg
    return best[1], best[0]


def main():
    pts = {}
    for name, q in STOPS:
        if q is None:
            continue
        pts[name] = q if isinstance(q, tuple) else geocode(q)
    way = [pts[n] for n, q in STOPS if n in VIA]
    straight = sum(math.dist(*planar([[a[1], a[0]], [b[1], b[0]]])) for a, b in zip(way, way[1:]))
    url = "https://router.project-osrm.org/route/v1/driving/" + ";".join(f"{lon},{lat}" for lat, lon in way) + "?overview=full&geometries=geojson"
    route = get(url)["routes"][0]
    coords = route["geometry"]["coordinates"]
    length = route["distance"]
    print(f"route: {len(coords)} points, {length:.0f} m (straight-line sum {straight:.0f} m)")
    if length > MAX_DETOUR * straight:
        raise SystemExit("route is a big detour; check the waypoints")

    pos = {n: along(coords, *p) for n, p in pts.items()}
    sss = (pos["De Joya Compound"][0] + pos["Don Ramos"][0]) / 2
    xy = planar(coords)
    cum = [0.0]
    for (x1, y1), (x2, y2) in zip(xy, xy[1:]):
        cum.append(cum[-1] + math.hypot(x2 - x1, y2 - y1))
    pos["SSS Batangas"] = (sss, 0.0)
    for name, (m, off) in pos.items():
        if name not in VIA:  # snap onto the route; same planar metres as along()
            pts[name] = point_at(coords, cum, m)
        elif off > 150:
            raise SystemExit(f"{name} is {off:.0f} m from the route; check its coordinates")

    with open(HERE / "stops.csv", "w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["stop_id", "name", "lat", "lon", "order", "verified"])
        last = -1.0
        for k, (name, _) in enumerate(STOPS, start=1):
            lat, lon = pts[name]
            m, off = pos[name]
            print(f"  stop {k} {name:30s} {m:7.0f} m along, {off:5.0f} m off the route")
            if m <= last:
                raise SystemExit(f"stop {name} is not after the previous stop along the route")
            last = m
            w.writerow([k, name, f"{lat:.7f}", f"{lon:.7f}", k, "false"])

    (HERE / "route.geojson").write_text(json.dumps({
        "type": "FeatureCollection",
        "features": [{"type": "Feature", "properties": {
            "name": "Lyceum -> Batangas City Grand Terminal",
            "source": "OSRM public router through stops read from the unofficial Batangas City jeepney line map",
            "verified": False}, "geometry": {"type": "LineString", "coordinates": coords}}],
    }) + "\n")


if __name__ == "__main__":
    main()
