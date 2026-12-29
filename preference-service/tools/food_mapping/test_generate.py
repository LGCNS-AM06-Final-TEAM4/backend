import json
import tempfile
import unittest
import zipfile
from copy import deepcopy
from pathlib import Path
from unittest.mock import patch

import generate as gen


class MappingTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.source = Path(tmp.name) / "sample.zip"
        sample = [
            ("01", 8821, "육개장 갈비탕"), ("02", 8110, "국물떡볶이"),
            ("03", 8111, "새우 교자"), ("04", 9452, "홈파티 치즈 플래터"),
            ("05", 1742, "디저트"), ("06", 8106, "저당 도시락"),
            ("07", 8110, "정통 쌀떡볶이 소스"), ("08", 8110, "떡구이 떡볶이"),
        ]
        products = [dict(product_id=k, product_type_id=t, name=n, recommendable=True,
                         is_sold_out=False, price_krw=1000, preference_match_candidate_ids=[t])
                    for k, t, n in sample]
        dictionary = json.dumps([dict(id=t, match_eligible=True) for t in sorted({t for _, t, _ in sample})]).encode()
        product_bytes = b"\n".join(json.dumps(p).encode() for p in products)
        with zipfile.ZipFile(self.source, "w") as z:
            z.writestr("attribute-dictionary.json", dictionary)
            z.writestr("products.jsonl", product_bytes)
            z.writestr("manifest.json", json.dumps(dict(
                files={"products.jsonl": {"sha256": gen.digest(product_bytes)}},
                dataset_version="test", dictionary_version=gen.DICTIONARY)))
        pinned = patch.object(gen, "DICTIONARY_HASH", gen.digest(dictionary))
        pinned.start()
        self.addCleanup(pinned.stop)
        self.snapshot = dict(catalogVersion="test", manifest=dict(dictionaryVersion=gen.DICTIONARY,
                             dictionaryContentSha256=gen.DICTIONARY_HASH, itemCount=len(sample)),
                             items=[dict(productId=k, productVersion="3", productTypeId=str(t),
                                         attributeIds=[str(t)], recommendable=True, saleStatus="ON_SALE")
                                    for k, t, _ in sample])

    def test_six_cards_and_explicit_review(self):
        draft = gen.generate(self.source, self.snapshot)
        review = deepcopy(draft)
        for row in review["candidates"]:
            row["decision"] = "APPROVE"
        with self.assertRaises(ValueError):
            gen.publish(draft, review, "v1")
        review["candidates"][-1]["decision"] = "HOLD"
        entries = gen.publish(draft, review, "v1")["entries"]
        self.assertEqual(set(gen.DIRECT), {r["foodIds"][0] for r in entries})
        self.assertEqual([r["productId"] for r in entries], ["01", "02", "03", "04", "05", "06"])
        review["candidates"][-1]["decision"] = "MANUAL_APPROVE"
        self.assertEqual(len(gen.publish(draft, review, "v1")["entries"]), 7)

    def test_unknown_or_stale_review_is_never_published(self):
        unbound = gen.generate(self.source)
        with self.assertRaises(ValueError):
            gen.publish(unbound, unbound, "v1")
        draft = gen.generate(self.source, self.snapshot)
        with self.assertRaises(ValueError):
            gen.publish(draft, draft, "v1")
        review = deepcopy(draft)
        review["candidates"][0]["decision"] = "APPROVE"
        self.snapshot["items"][0]["productVersion"] = "4"
        with self.assertRaises(ValueError):
            gen.publish(gen.generate(self.source, self.snapshot), review, "v2")

    def test_snapshot_integrity(self):
        for change in ("dictionary", "duplicate", "missing", "attributes"):
            snapshot = deepcopy(self.snapshot)
            if change == "dictionary":
                snapshot["manifest"]["dictionaryVersion"] = "other"
            elif change == "duplicate":
                snapshot["items"][1]["productId"] = "01"
            elif change == "missing":
                snapshot["items"].pop()
            else:
                snapshot["items"][0]["attributeIds"] = []
            with self.subTest(change=change), self.assertRaises(ValueError):
                gen.generate(self.source, snapshot)

    def test_ambiguous_products(self):
        for kind, name in [(8110, "떡볶이면"), (8110, "떡볶이맛 젤리"), (8111, "새우 버거"),
                           (8106, "도시락 밑반찬"), (9452, "자연치즈"), (9099, "마른안주"),
                           (8821, "로제마라탕"), (8110, "[떡볶이집] 치킨텐더")]:
            with self.subTest(name=name):
                self.assertFalse(gen.classify(dict(name=name, product_type_id=kind), {kind}))


if __name__ == "__main__":
    unittest.main()
