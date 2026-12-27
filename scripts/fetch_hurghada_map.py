#!/usr/bin/env python3
"""
Fetches high-precision Hurghada road network (6-decimal coords, roundabout flags, oneway lanes),
Red Sea coastline, districts/neighborhoods, and comprehensive multi-alias POIs (nodes, ways, relations)
from OpenStreetMap via Overpass API, enriched with verified Hurghada public landmarks.
Writes compact gzipped offline asset: app/src/main/assets/hurghada_map.bin
"""
import gzip
import json
import os
import time
import urllib.parse
import urllib.request
from collections import defaultdict, deque

# Full Hurghada corridor: from Sahl Hasheesh south up to northern El Ahyaa
MIN_LAT, MIN_LON, MAX_LAT, MAX_LON = 26.98, 33.71, 27.36, 33.92
BBOX = f"{MIN_LAT},{MIN_LON},{MAX_LAT},{MAX_LON}"
COORD_SCALE = 1000000  # 6 decimal places (~11 cm precision)

OVERPASS_MIRRORS = [
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
    "https://overpass.private.coffee/api/interpreter",
    "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
]

ROAD_CLASSES = {
    "motorway": 1, "motorway_link": 1,
    "trunk": 1, "trunk_link": 1,
    "primary": 1, "primary_link": 1,
    "secondary": 2, "secondary_link": 2,
    "tertiary": 3, "tertiary_link": 3,
    "unclassified": 4, "residential": 4,
    "living_street": 5, "service": 5, "track": 5,
}

# Verified major Hurghada landmarks checked via Nominatim during cloud build ONLY if missing from OSM dump
KEY_HURGHADA_LANDMARKS = [
    ("مكتبة مصر العامة", "Misr Public Library", "مكتبة", "Misr Public Library Hurghada"),
    ("نادي الغردقة الرياضي", "Hurghada Sporting Club", "نادي", "Hurghada Sporting Club"),
    ("موقف الدهار", "El Dahar Bus Station", "موقف", "Dahar Bus Station Hurghada"),
    ("مستشفى الغردقة العام", "Hurghada General Hospital", "مستشفى", "Hurghada General Hospital"),
    ("سينزو مول", "Senzo Mall", "مول", "Senzo Mall Hurghada"),
    ("سيتي سنتر الغردقة", "Hurghada City Center", "مول", "Hurghada City Center"),
    ("مطار الغردقة الدولي", "Hurghada International Airport", "مطار", "Hurghada International Airport"),
    ("مسجد الميناء الكبير", "Al Mina Mosque", "مسجد", "Al Mina Mosque Hurghada"),
    ("مارينا الغردقة", "Hurghada Marina", "مارينا", "Hurghada Marina"),
    ("سوق الدهار", "El Dahar Market", "سوق", "Dahar Market Hurghada"),
    ("الممشى السياحي", "El Mamsha Promenade", "معلم", "El Mamsha Hurghada"),
    ("جراند أكواريوم الغردقة", "Hurghada Grand Aquarium", "معلم", "Hurghada Grand Aquarium"),
]

def query_overpass(ql_query: str, label: str) -> dict:
    data = urllib.parse.urlencode({"data": ql_query}).encode("utf-8")
    last_err = None
    for attempt in range(3):
        for url in OVERPASS_MIRRORS:
            try:
                print(f"[{label}] Querying {url} (attempt {attempt + 1})...", flush=True)
                req = urllib.request.Request(
                    url,
                    data=data,
                    headers={
                        "User-Agent": "HurghadaNavMVP-Builder/1.7 (personal offline map)",
                        "Accept": "application/json",
                    },
                )
                with urllib.request.urlopen(req, timeout=150) as resp:
                    raw = resp.read().decode("utf-8")
                    parsed = json.loads(raw)
                    elements = parsed.get("elements", [])
                    print(f"[{label}] Got {len(elements)} elements from {url}", flush=True)
                    if len(elements) > 0:
                        return parsed
            except Exception as e:
                print(f"[{label}] Mirror {url} failed: {e}", flush=True)
                last_err = e
        time.sleep(4)
    raise RuntimeError(f"Failed to fetch {label} from all Overpass mirrors: {last_err}")

def nominatim_lookup_hurghada(query: str):
    """Cloud-build verified lookup bounded strictly to Hurghada."""
    try:
        q = urllib.parse.urlencode({
            "q": query,
            "format": "json",
            "limit": "1",
            "bounded": "1",
            "viewbox": f"{MIN_LON},{MAX_LAT},{MAX_LON},{MIN_LAT}",
        })
        req = urllib.request.Request(
            f"https://nominatim.openstreetmap.org/search?{q}",
            headers={"User-Agent": "HurghadaNavMVP-Builder/1.7 (personal offline map)"},
        )
        with urllib.request.urlopen(req, timeout=15) as resp:
            arr = json.loads(resp.read().decode("utf-8"))
            if arr:
                lat = float(arr[0]["lat"])
                lon = float(arr[0]["lon"])
                if MIN_LAT <= lat <= MAX_LAT and MIN_LON <= lon <= MAX_LON:
                    return lat, lon
    except Exception as e:
        print(f"[nominatim] skipped '{query}': {e}", flush=True)
    return None

def stitch_coastlines(coast_raw: dict):
    cnodes = {}
    ways = []
    for el in coast_raw.get("elements", []):
        if el.get("type") == "node":
            cnodes[el["id"]] = (el["lat"], el["lon"])
        elif el.get("type") == "way":
            nds = [n for n in el.get("nodes", []) if n in cnodes]
            if len(nds) >= 2:
                ways.append(nds)

    if not ways:
        return [], []

    start_map = defaultdict(list)
    for idx, nds in enumerate(ways):
        start_map[nds[0]].append(idx)

    used = [False] * len(ways)
    chains = []
    for idx, nds in enumerate(ways):
        if used[idx]:
            continue
        used[idx] = True
        chain = list(nds)
        while True:
            tail = chain[-1]
            nxt_idx = next((j for j in start_map.get(tail, []) if not used[j]), None)
            if nxt_idx is None:
                break
            used[nxt_idx] = True
            chain.extend(ways[nxt_idx][1:])
        chains.append(chain)

    merged = True
    while merged:
        merged = False
        for i in range(len(chains)):
            if chains[i] is None:
                continue
            for j in range(len(chains)):
                if i == j or chains[j] is None:
                    continue
                if chains[i][-1] == chains[j][0]:
                    chains[i].extend(chains[j][1:])
                    chains[j] = None
                    merged = True
                    break
        chains = [c for c in chains if c is not None]

    sea_lines = []
    islands = []
    for ch in chains:
        if len(ch) < 4:
            continue
        pts = []
        last_lat, last_lon = None, None
        for nid in ch:
            lat, lon = cnodes[nid]
            if last_lat is not None:
                if abs(lat - last_lat) < 0.00010 and abs(lon - last_lon) < 0.00010:
                    continue
            pts.append(int(round(lat * COORD_SCALE)))
            pts.append(int(round(lon * COORD_SCALE)))
            last_lat, last_lon = lat, lon
        if len(pts) < 6:
            continue
        if ch[0] == ch[-1]:
            islands.append(pts)
        else:
            if pts[0] < pts[-2]:
                rev = []
                for k in range(len(pts) - 2, -1, -2):
                    rev.append(pts[k])
                    rev.append(pts[k + 1])
                pts = rev
            sea_lines.append(pts)

    sea_lines.sort(key=len, reverse=True)
    return sea_lines[:4], islands[:15]

def collect_aliases(tags: dict, extra_arabic_hint: str = ""):
    name_ar = tags.get("name:ar", "").strip()
    name_en = tags.get("name:en", "").strip()
    name_def = tags.get("name", "").strip()
    brand = (tags.get("brand:ar") or tags.get("brand") or tags.get("operator") or "").strip()
    primary = name_ar or name_def or name_en or brand
    if not primary:
        return "", "", ""

    secondary = ""
    if name_en and name_en.lower() != primary.lower():
        secondary = name_en
    elif name_def and name_def.lower() != primary.lower():
        secondary = name_def

    alias_keys = (
        "name", "name:ar", "name:en", "int_name", "alt_name", "alt_name:ar", "alt_name:en",
        "short_name", "short_name:ar", "old_name", "official_name", "brand", "brand:ar", "brand:en",
        "operator", "operator:ar", "addr:street", "addr:place"
    )
    seen = {primary.lower()}
    if secondary:
        seen.add(secondary.lower())
    extras = []
    for k in alias_keys:
        v = tags.get(k, "").strip()
        if not v:
            continue
        for part in v.replace(";", "|").split("|"):
            p = part.strip()
            if len(p) >= 2 and p.lower() not in seen:
                seen.add(p.lower())
                extras.append(p)
    if extra_arabic_hint and extra_arabic_hint.lower() not in seen:
        extras.append(extra_arabic_hint)
    return primary, secondary, "|".join(extras[:7])

def main():
    roads_query = f"""
    [out:json][timeout:150];
    (
      way["highway"~"^(motorway|motorway_link|trunk|trunk_link|primary|primary_link|secondary|secondary_link|tertiary|tertiary_link|unclassified|residential|living_street|service|track)$"]({BBOX});
    );
    (._;>;);
    out body;
    """

    # Split POI fetches into 2 fast queries so Overpass NEVER times out and we capture EVERY mapped place in Hurghada!
    poi_nodes_query = f"""
    [out:json][timeout:90];
    (
      node["name"]({BBOX});
      node["name:ar"]({BBOX});
      node["name:en"]({BBOX});
      node["brand"]({BBOX});
    );
    out body;
    """

    poi_areas_query = f"""
    [out:json][timeout:110];
    (
      way["name"][!"highway"]({BBOX});
      way["name:ar"][!"highway"]({BBOX});
      way["name:en"][!"highway"]({BBOX});
      relation["name"][!"route"][!"boundary"]({BBOX});
    );
    out center;
    """

    coast_query = f"""
    [out:json][timeout:60];
    (
      way["natural"="coastline"]({BBOX});
    );
    (._;>;);
    out body;
    """

    roads_raw = query_overpass(roads_query, "roads")

    poi_elements = []
    try:
        poi_elements.extend(query_overpass(poi_nodes_query, "poi-nodes").get("elements", []))
    except Exception as e:
        print(f"[poi-nodes] Warning: {e}", flush=True)
    try:
        poi_elements.extend(query_overpass(poi_areas_query, "poi-areas").get("elements", []))
    except Exception as e:
        print(f"[poi-areas] Warning: {e}", flush=True)

    try:
        coast_raw = query_overpass(coast_query, "coastline")
        sea_lines, islands = stitch_coastlines(coast_raw)
        print(f"[coastline] Stitched {len(sea_lines)} main coast chains, {len(islands)} islands", flush=True)
    except Exception as e:
        print(f"[coastline] Warning: coastline query failed ({e}), skipping water layer.", flush=True)
        sea_lines, islands = [], []

    osm_nodes = {}
    osm_ways = []
    for el in roads_raw.get("elements", []):
        t = el.get("type")
        if t == "node":
            osm_nodes[el["id"]] = (el["lat"], el["lon"])
        elif t == "way":
            tags = el.get("tags", {})
            hw = tags.get("highway", "")
            if hw not in ROAD_CLASSES:
                continue
            if tags.get("access") in ("private", "no", "customers"):
                continue
            if tags.get("motor_vehicle") in ("no", "private") or tags.get("motorcycle") in ("no", "private") or tags.get("vehicle") in ("no", "private"):
                continue
            if tags.get("foot") == "designated" and tags.get("motor_vehicle") != "yes":
                continue
            if tags.get("narrow") == "yes":
                continue
            # Exclude alleys, driveways, parking aisles, stairs, and unpaved desert/back-alley tracks
            if hw == "service" and tags.get("service") in ("parking_aisle", "driveway", "alley", "emergency_access"):
                continue
            if hw == "track" and tags.get("surface") not in ("asphalt", "paved", "concrete") and tags.get("motor_vehicle") != "yes":
                continue
            # Skip ultra-narrow walkways (< 2.3m wide) that motorcycles cannot safely ride
            raw_w = tags.get("width", "").replace("m", "").strip()
            try:
                if raw_w and float(raw_w) < 2.3:
                    continue
            except ValueError:
                pass
            nds = [n for n in el.get("nodes", []) if n in osm_nodes]
            if len(nds) < 2:
                continue
            osm_ways.append((el["id"], tags, nds))

    print(f"Filtered ways: {len(osm_ways)}, total raw nodes: {len(osm_nodes)}", flush=True)
    if len(osm_ways) < 200:
        raise RuntimeError(f"Too few Hurghada roads downloaded ({len(osm_ways)}). Aborting build.")

    adj = defaultdict(set)
    for _, _, nds in osm_ways:
        for i in range(len(nds) - 1):
            u, v = nds[i], nds[i + 1]
            adj[u].add(v)
            adj[v].add(u)

    visited = set()
    largest_comp = set()
    for start_node in adj:
        if start_node in visited:
            continue
        comp = set()
        q = deque([start_node])
        visited.add(start_node)
        while q:
            cur = q.popleft()
            comp.add(cur)
            for nxt in adj[cur]:
                if nxt not in visited:
                    visited.add(nxt)
                    q.append(nxt)
        if len(comp) > len(largest_comp):
            largest_comp = comp

    print(f"Main connected Hurghada road component: {len(largest_comp)} nodes", flush=True)

    node_id_to_idx = {}
    nodes_flat = []

    def get_node_idx(osm_id):
        idx = node_id_to_idx.get(osm_id)
        if idx is None:
            idx = len(node_id_to_idx)
            node_id_to_idx[osm_id] = idx
            lat, lon = osm_nodes[osm_id]
            nodes_flat.append(int(round(lat * COORD_SCALE)))
            nodes_flat.append(int(round(lon * COORD_SCALE)))
        return idx

    name_to_idx = {"": 0}
    names_list = [""]

    def get_name_idx(name_str):
        s = (name_str or "").strip()
        if not s:
            return 0
        idx = name_to_idx.get(s)
        if idx is None:
            idx = len(names_list)
            name_to_idx[s] = idx
            names_list.append(s)
        return idx

    ways_compact = []
    street_pois = {}

    for way_id, tags, nds in osm_ways:
        if nds[0] not in largest_comp:
            continue
        hw = tags["highway"]
        rclass = ROAD_CLASSES[hw]
        junction = tags.get("junction", "")
        is_roundabout = junction in ("roundabout", "circular")
        is_link = hw.endswith("_link")

        flags = 0
        if is_roundabout:
            flags |= 1
        if is_link:
            flags |= 2

        ow_tag = tags.get("oneway", "")
        if ow_tag in ("yes", "true", "1") or is_roundabout:
            oneway = 1
        elif ow_tag == "-1":
            oneway = -1
        else:
            oneway = 0

        display_name, secondary_name, alias_str = collect_aliases(tags)
        n_idx = get_name_idx(display_name)

        mapped_nodes = [get_node_idx(n) for n in nds]
        ways_compact.append([int(way_id), rclass, oneway, n_idx, flags] + mapped_nodes)

        if display_name and display_name.lower() not in street_pois:
            mid_nid = nds[len(nds) // 2]
            mlat, mlon = osm_nodes[mid_nid]
            cat = "ميدان" if is_roundabout else "شارع"
            prio = 1 if is_roundabout else 3
            street_pois[display_name.lower()] = [
                int(round(mlat * COORD_SCALE)),
                int(round(mlon * COORD_SCALE)),
                display_name,
                secondary_name,
                cat,
                prio,
                alias_str,
            ]

    pois_list = []
    districts_list = []
    seen_pois = set()
    seen_districts = set()
    all_poi_names_lower = set()

    cat_map = {
        "hotel": ("فندق", 1), "resort": ("منتجع", 1), "guest_house": ("فندق", 2), "hostel": ("فندق", 2), "apartment": ("فندق", 2),
        "hospital": ("مستشفى", 1), "clinic": ("عيادة", 2), "pharmacy": ("صيدلية", 2), "doctors": ("عيادة", 2), "dentist": ("عيادة", 2),
        "library": ("مكتبة", 1), "community_centre": ("مركز ثقافي", 1), "arts_centre": ("مركز ثقافي", 1),
        "sports_centre": ("نادي", 1), "stadium": ("نادي", 1), "fitness_centre": ("جيم", 2), "pitch": ("ملعب", 2),
        "fuel": ("بنزينة", 1), "bank": ("بنك", 2), "atm": ("ATM", 3), "post_office": ("بريد", 2),
        "restaurant": ("مطعم", 2), "cafe": ("كافيه", 2), "fast_food": ("مطعم", 2), "bakery": ("مخبز", 2),
        "mall": ("مول", 1), "supermarket": ("سوبر ماركت", 2), "department_store": ("مول", 1), "convenience": ("ماركت", 3),
        "mosque": ("مسجد", 1), "place_of_worship": ("مسجد", 1), "church": ("كنيسة", 1),
        "school": ("مدرسة", 2), "college": ("كلية", 2), "university": ("جامعة", 1), "kindergarten": ("حضانة", 2),
        "police": ("شرطة", 1), "townhall": ("مبنى حكومي", 1), "courthouse": ("محكمة", 1), "government": ("مبنى حكومي", 1),
        "bus_station": ("موقف", 1), "station": ("موقف", 1), "ferry_terminal": ("ميناء", 1), "aerodrome": ("مطار", 1),
        "beach": ("شاطئ", 1), "marina": ("مارينا", 1), "attraction": ("معلم", 1), "aquarium": ("معلم", 1), "park": ("حديقة", 2),
        "square": ("ميدان", 1), "marketplace": ("سوق", 1), "commercial": ("تجاري", 2), "residential": ("كمبوند", 2),
    }

    district_places = {"suburb", "neighbourhood", "quarter", "district", "town", "city", "locality", "village"}

    for el in poi_elements:
        tags = el.get("tags", {})
        if "lat" in el and "lon" in el:
            lat, lon = el["lat"], el["lon"]
        elif "center" in el:
            lat, lon = el["center"]["lat"], el["center"]["lon"]
        else:
            continue

        place_tag = tags.get("place", "")
        raw_cat = (
            tags.get("tourism")
            or tags.get("amenity")
            or tags.get("shop")
            or tags.get("leisure")
            or tags.get("aeroway")
            or tags.get("office")
            or tags.get("healthcare")
            or tags.get("building")
            or tags.get("landuse")
            or ""
        )
        if raw_cat == "place_of_worship" and tags.get("religion") == "christian":
            raw_cat = "church"

        if place_tag in district_places:
            cat, prio = "منطقة", 1
        else:
            cat, prio = cat_map.get(raw_cat, ("مكان", 3))

        arabic_hint = cat if cat not in ("مكان", "شارع") else ""
        primary, secondary, alias_str = collect_aliases(tags, extra_arabic_hint=arabic_hint)
        if not primary or len(primary) < 2:
            continue

        if place_tag in district_places:
            dkey = primary.lower()
            if dkey not in seen_districts:
                seen_districts.add(dkey)
                districts_list.append([int(round(lat * COORD_SCALE)), int(round(lon * COORD_SCALE)), primary])
        else:
            low_all = f"{primary} {secondary} {alias_str}".lower()
            if any(k in low_all for k in (
                "مكتبة", "مكتبه", "نادي", "موقف", "فندق", "مستشفى", "مستشفي", "مول", "ميدان", "مسجد",
                "مارينا", "مطار", "بنزينة", "بنزينه", "سوق", "شاطئ", "قرية", "قريه", "كمبوند", "كنيسة",
                "library", "club", "hotel", "resort", "mall", "hospital", "station", "marina",
                "airport", "mosque", "church", "square", "plaza", "carrefour", "senzo", "hilton", "sheraton"
            )):
                prio = 1

        key = (primary.lower(), round(lat, 3), round(lon, 3))
        if key in seen_pois:
            continue
        seen_pois.add(key)
        all_poi_names_lower.add(primary.lower())
        if secondary:
            all_poi_names_lower.add(secondary.lower())
        pois_list.append([
            int(round(lat * COORD_SCALE)),
            int(round(lon * COORD_SCALE)),
            primary,
            secondary,
            cat,
            prio,
            alias_str,
        ])

    # Cloud-verified enrichment for famous Hurghada landmarks if missing from OSM dump
    for ar_name, en_name, cat, nom_q in KEY_HURGHADA_LANDMARKS:
        already = any(
            ar_name.lower() in n or en_name.lower() in n
            for n in all_poi_names_lower
        )
        if already:
            continue
        res = nominatim_lookup_hurghada(nom_q)
        time.sleep(1.1)  # Respect Nominatim rate limit
        if res is not None:
            lat, lon = res
            print(f"[enrichment] Added verified landmark: {ar_name} ({en_name}) @ {lat:.5f},{lon:.5f}", flush=True)
            pois_list.append([
                int(round(lat * COORD_SCALE)),
                int(round(lon * COORD_SCALE)),
                ar_name,
                en_name,
                cat,
                1,
                f"{en_name}|{cat}",
            ])

    for sp in street_pois.values():
        key = (sp[2].lower(), round(sp[0] / COORD_SCALE, 3), round(sp[1] / COORD_SCALE, 3))
        if key not in seen_pois:
            seen_pois.add(key)
            pois_list.append(sp)

    payload = {
        "meta": {
            "city": "Hurghada",
            "coordScale": COORD_SCALE,
            "minLat": MIN_LAT,
            "maxLat": MAX_LAT,
            "minLon": MIN_LON,
            "maxLon": MAX_LON,
            "nodeCount": len(node_id_to_idx),
            "wayCount": len(ways_compact),
            "poiCount": len(pois_list),
            "districtCount": len(districts_list),
        },
        "nodes": nodes_flat,
        "ways": ways_compact,
        "names": names_list,
        "pois": pois_list,
        "districts": districts_list,
        "coast": sea_lines,
        "islands": islands,
    }

    root_dir = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    out_path = os.path.join(root_dir, "app", "src", "main", "assets", "hurghada_map.bin")
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    raw_bytes = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    with gzip.open(out_path, "wb", compresslevel=9) as gz:
        gz.write(raw_bytes)

    gz_size = os.path.getsize(out_path)
    print(
        f"SUCCESS! Wrote {out_path}: {len(node_id_to_idx)} nodes, {len(ways_compact)} ways, "
        f"{len(pois_list)} POIs, {len(districts_list)} districts | Raw={len(raw_bytes)/1024:.1f} KB -> BIN={gz_size/1024:.1f} KB",
        flush=True,
    )

if __name__ == "__main__":
    main()
