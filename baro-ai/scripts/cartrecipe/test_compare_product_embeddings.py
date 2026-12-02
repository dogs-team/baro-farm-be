import io
import json
import unittest
from unittest.mock import patch

from compare_product_embeddings import family_errors, rank_model, read_catalog
from embed_catalog import DIMS


class ProductEmbeddingComparisonTest(unittest.TestCase):
    def test_wrong_family_counts_slots_and_distinct_queries(self):
        labels = {"potato": "채소", "peeled": "채소", "onion": "채소", "chips": "과자", "snack": "과자"}
        ranked = {"potato": [{"productId": p} for p in ("chips", "snack", "peeled")],
                  "peeled": [{"productId": p} for p in ("potato", "onion", "snack")]}
        self.assertEqual({"queries": 2, "slots": 6, "wrongFamilySlots": 3,
                          "queriesWithWrongFamily": 2, "wrongFamilyAtRank1": 1}, family_errors(ranked, labels))

    def test_same_catalog_and_dimensions_independent_rankings(self):
        snapshot = "상품ID,판매상품명\n1,생강\n2,햇생강\n3,생강청\n4,감자\n".encode("utf-8-sig")
        products = read_catalog(snapshot)
        seen = []

        def embeddings(request, timeout):
            payload = json.loads(request.data)
            seen.append(payload)
            positions = {"생강": 0, "햇생강": 0, "생강청": 1, "감자": 2}
            if payload["model"] == "text-embedding-3-large":
                positions.update({"햇생강": 1, "생강청": 0})
            data = []
            for i, name in enumerate(payload["input"]):
                vector = [0.0] * DIMS
                vector[positions[name]] = 1.0
                data.append({"index": i, "embedding": vector})
            return io.BytesIO(json.dumps({"model": payload["model"], "data": data[::-1]}).encode())

        with patch("embed_catalog.urllib.request.urlopen", side_effect=embeddings):
            for model, first in (("text-embedding-3-small", "2"), ("text-embedding-3-large", "3")):
                result = rank_model(products, ["1"], model, "stub-key")["1"]
                self.assertEqual(first, result[0]["productId"])
                self.assertEqual({"2", "3", "4"}, {item["productId"] for item in result})
        self.assertEqual(seen[0]["input"], seen[1]["input"])
        self.assertEqual([768, 768], [r["dimensions"] for r in seen])
