"""온보딩 전용 음식 분류판 생성. Python 3.10+, 표준 라이브러리만 사용."""
import argparse
import hashlib
import json
import re
import zipfile
from pathlib import Path

DICTIONARY = "integrated-numeric-v1.1.0"
DICTIONARY_HASH = "a5b810051fdf57c34e97bbe7018ef1b1f764a30c6800f6c5e6926f366132d156"
DIRECT = {
    "KOREAN": {1163, 1181, 1211, 1623, 10617},
    "BUNSIK": {924, 1172, 1202},
    "CONVENIENCE": {625, 630, 633, 637, 650, 1080},
    "DESSERT": {1742, 1745, 1770, 7851, 7853, 8873, 8875, 9661},
    "LUNCH_BOX": {916, 919, 945},
    "PARTY": set(),
}
# 혼합 유형은 상품명까지 대조한다. 브랜드, 가격, 알레르기 표기는 근거로 쓰지 않는다.
MENUS = {
    8821: ("KOREAN", r"김치찌개|된장찌개|육개장|미역국|삼계탕|곰탕|설렁탕|갈비탕|청국장|감자탕|부대찌개|순두부찌개|콩나물국|국밥|해장국|순[댓대]국|추어탕|황태국|떡국|소고기무국|된장국|소고기뭇국"),
    8110: ("BUNSIK", r"떡볶[이기](?!면|맛|소스|양념|용)|떡꼬치|김말이|라볶이|쫄볶이|야채순대|(?<!국)물떡(?!볶)"),
    8111: ("CONVENIENCE", r"만두(?!피|맛)|교자|완탕|딤섬|샤오롱바오"),
    8106: ("LUNCH_BOX", r"도시락(?!용|반찬|밑반찬|통)"),
    9452: ("PARTY", r"홈파티.*치즈플래터"),
    9099: ("PARTY", r"홈파티.*마른안주플래터"),
}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def unique(rows):
    index = {}
    for row in rows:
        key = row["productId"]
        require(isinstance(key, str) and key.strip() and key not in index, f"invalid/duplicate ID {key}")
        index[key] = row
    return index


def classify(product, attrs):
    reasons = {}
    for food, pool in DIRECT.items():
        matched = attrs & pool
        if matched:
            reasons[food] = sorted(matched)
    kind = product["product_type_id"]
    if kind in MENUS and kind in attrs:
        food, pattern = MENUS[kind]
        title = re.sub(r"\[[^\]]*\]|\s+", "", product["name"])
        if re.search(pattern, title):
            reasons[food] = [kind]
        elif kind == 8821 and attrs & {1556, 1516, 1593, 1574}:
            reasons[food] = [kind, min(attrs & {1556, 1516, 1593, 1574})]
    return reasons


def generate(source, snapshot=None):
    with zipfile.ZipFile(source) as archive:
        def read(name):
            key, = [k for k in archive.namelist() if Path(k).name == name]
            return archive.read(key)
        meta = json.loads(read("manifest.json"))
        dictionary = read("attribute-dictionary.json")
        products = read("products.jsonl")
    require(meta["dictionary_version"] == DICTIONARY and digest(dictionary) == DICTIONARY_HASH,
            "dictionary changed: review rule IDs first")
    require(meta["files"]["products.jsonl"]["sha256"] == digest(products), "product hash mismatch")
    allowed = {a["id"] for a in json.loads(dictionary) if a["match_eligible"]}
    catalog = None
    if snapshot is not None:
        manifest = snapshot["manifest"]
        catalog = snapshot["catalogVersion"]
        require(isinstance(catalog, str) and catalog.strip() and manifest["dictionaryVersion"] == DICTIONARY
                and manifest["dictionaryContentSha256"] == DICTIONARY_HASH, "snapshot version mismatch")
        items = unique(snapshot["items"])
        require(len(items) == manifest["itemCount"], "incomplete snapshot")
    candidates = []
    seen = set()
    for p in map(json.loads, products.splitlines()):
        key = p["product_id"]
        require(isinstance(key, str) and key.strip() and key not in seen, f"invalid source ID {key}")
        seen.add(key)
        if p["recommendable"] is False or p["is_sold_out"] is not False or (p["price_krw"] or 0) <= 0:
            continue
        attrs = allowed.intersection(p["preference_match_candidate_ids"])
        reasons = classify(p, attrs)
        if not reasons:
            continue
        kind = str(p["product_type_id"])
        revision = None
        if snapshot is not None:
            item = items.get(key)
            require(item is not None, f"missing candidate {key}")
            if item["recommendable"] is not True or item["saleStatus"] != "ON_SALE":
                continue
            revision = item["productVersion"]
            require(isinstance(revision, str) and re.fullmatch("0|[1-9][0-9]*", revision)
                    and item["productTypeId"] == kind and set(item["attributeIds"]) == set(map(str, attrs)),
                    f"stale candidate {key}")
        for food, required in sorted(reasons.items()):
            manual = food == "BUNSIK" and re.search("소스|떡구이", p["name"]) is not None
            candidates.append(dict(productId=key, name=p["name"], productVersion=revision,
                                   productTypeId=kind, requiredAttributeIds=list(map(str, required)),
                                   foodId=food, manual=manual, decision="HOLD"))
    require(candidates, "no candidates")
    return dict(datasetVersion=meta["dataset_version"], productsSha256=digest(products),
                dictionaryVersion=DICTIONARY, catalogVersion=catalog, candidates=candidates)


def publish(draft, review, version):
    require(draft["catalogVersion"] and version and version.strip() == version, "snapshot and version required")
    rows = review["candidates"]
    require(len(rows) == len(draft["candidates"]), "review size mismatch")
    reset = [dict(row, decision="HOLD") for row in rows]
    require(dict(review, candidates=reset) == draft, "review source, rule or snapshot changed")
    entries = {}
    for row in rows:
        decision = row["decision"]
        require(decision in {"HOLD", "REJECT", "APPROVE", "MANUAL_APPROVE"}, "unknown decision")
        if decision in {"HOLD", "REJECT"}:
            continue
        require(decision == ("MANUAL_APPROVE" if row["manual"] else "APPROVE"), "wrong approval type")
        key = row["productId"]
        entry = entries.setdefault(key, dict(productId=key, productVersion=row["productVersion"],
                                             productTypeId=row["productTypeId"], requiredAttributeIds=[], foodIds=[]))
        require(row["foodId"] not in entry["foodIds"], "duplicate approval")
        entry["foodIds"].append(row["foodId"])
        entry["requiredAttributeIds"] = sorted(set(entry["requiredAttributeIds"] + row["requiredAttributeIds"]))
    require(entries, "no approved entries")
    return dict(schemaVersion="1", catalogVersion=draft["catalogVersion"], dictionaryVersion=DICTIONARY,
                mappingVersion=version, entries=[entries[k] for k in sorted(entries)])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--snapshot", type=Path)
    parser.add_argument("--review", type=Path)
    parser.add_argument("--version")
    args = parser.parse_args()
    require(bool(args.review) == bool(args.version), "use --review and --version together")
    draft = generate(args.source, json.loads(args.snapshot.read_bytes()) if args.snapshot else None)
    result = publish(draft, json.loads(args.review.read_bytes()), args.version) if args.review else draft
    content = json.dumps(result, ensure_ascii=False, indent=2, allow_nan=False).encode()
    with args.output.open("xb") as f:
        f.write(content)
    print(len(result["entries" if args.review else "candidates"]), "sha256", digest(content))


if __name__ == "__main__":
    main()
