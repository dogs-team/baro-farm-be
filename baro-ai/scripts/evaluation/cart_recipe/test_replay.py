import unittest
from unittest.mock import Mock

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

    def test_first_sufficient_inventory_and_repeated_product(self):
        product = {
            "id": "p", "productName": "감자", "price": 1500,
            "inventoryOptions": [
                {"inventoryId": "small", "quantity": 1},
                {"inventoryId": "enough", "quantity": 4},
                {"inventoryId": "large", "quantity": 5},
            ],
        }
        cart = {}

        def http(url, method="GET", owner=None, payload=None):
            if url == "base/products/p":
                return 200, {"data": product}
            if method == "POST":
                product_id = payload["productId"]
                cart[product_id] = cart.get(product_id, 0) + payload["quantity"]
                self.assertEqual(payload["inventoryId"], "enough")
                return 200, {}
            return 200, {"data": {"items": [
                {"productId": key, "quantity": count} for key, count in cart.items()
            ]}}

        expected = {}
        item = {"productId": "p", "quantity": 2}
        actual = prepare(http, "base", "buyer", [item, item], expected)
        self.assertEqual(expected, {"p": 4})
        self.assertEqual(actual, [{"productId": "p", "quantity": 4}])

    def test_changed_product_or_insufficient_inventory_leaves_expected_unchanged(self):
        product = {"id": "p", "productName": "감자", "inventoryOptions": [{"quantity": 1}, {"quantity": 1}]}
        http = Mock(return_value=(200, {"data": product}))
        for name, error in [("양파", "product drift"), ("감자", "inventory")]:
            with self.subTest(name=name):
                expected = {}
                item = {"productId": "p", "productName": name, "quantity": 2}
                with self.assertRaisesRegex(ValueError, error):
                    prepare(http, "base", "buyer", [item], expected)
                self.assertEqual(expected, {})

    def test_existing_cart_prevents_replay(self):
        with self.assertRaisesRegex(ValueError, "owner collision"):
            with disposable(Mock(), lambda query: "1", "base"):
                self.fail("기존 장바구니로 평가를 시작했습니다.")
