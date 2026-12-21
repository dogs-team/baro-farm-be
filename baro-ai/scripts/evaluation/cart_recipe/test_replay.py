import unittest
from .replay import prepare, disposable


class CartTests(unittest.TestCase):
    def test_wrong_cart_still_cleans_up(self):
        calls = []
        counts = iter(["0", "1", "0"])

        def sql(query):
            calls.append(query)
            return next(counts) if query.startswith("SELECT") else ""

        def http(url, method="GET", owner=None, payload=None):
            if "/products/" in url:
                return 200, {"data": {"id":"p", "productName":"감자", "price":1,
                    "inventoryOptions":[{"quantity":2, "inventoryId":"i"}]}}
            if method == "GET":
                return 200, {"data":{"items":[]}}
            return 200, {}

        with self.assertRaisesRegex(ValueError, "cart drift"):
            with disposable(http, sql, "base") as buyer:
                prepare(http, "base", buyer, [{"productId":"p", "quantity":1}], {})
        self.assertTrue(any("DELETE" in q for q in calls))
