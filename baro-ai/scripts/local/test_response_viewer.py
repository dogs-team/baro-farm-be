import unittest
from unittest.mock import patch
from uuid import uuid4

from response_viewer import DemoCart, SHOP


class ViewerTest(unittest.TestCase):
    @patch("response_viewer.local_http")
    def test_only_query_is_sent(self, http):
        for payload in ({}, {"query":"   "}, {"query":"국", "selectedItemIds":[]}, {"query":None}):
            with self.assertRaises(ValueError):
                self.cart.dispatch("/recommend", payload)
        http.assert_not_called()
        http.return_value = 200, dict(data=dict(missingRecommendations=[]))
        self.cart.dispatch("/recommend", {"query":"  국  "})
        self.assertEqual(http.call_args.args[-1], {"query":"국"})

    def setUp(self):
        self.cart = DemoCart(uuid4())
        self.pid, self.iid = str(uuid4()), str(uuid4())
        self.product = dict(id=self.pid, productStatus="ON_SALE", price=3000, inventoryOptions=[dict(inventoryId=self.iid, quantity=1)])
        self.cart.offers[self.pid] = 3000
        self.request = dict(productId=self.pid, inventoryId=self.iid)

    @patch("response_viewer.local_http")
    def test_add_rechecks_option_and_refreshes(self, http):
        updated = [self.request]
        http.side_effect = [(200, dict(data=self.product)), (200, dict(data=dict(items=[]))),
                            (200, {}), (200, dict(data=dict(items=updated)))]
        self.assertEqual(self.cart.dispatch("/add", self.request), updated)
        self.assertEqual(http.call_args_list[2].args,
                         (SHOP + "/carts/items", "POST", self.cart.owner,
                          dict(**self.request, quantity=1, unitPrice=3000)))
        with self.assertRaises(ValueError):
            self.cart.dispatch("/add", self.request)
        self.assertEqual(http.call_count, 4)

    @patch("response_viewer.local_http")
    def test_changed_price_or_stock_blocks_add(self, http):
        http.return_value = 200, dict(data=self.product)
        self.product["price"] += 1
        with self.assertRaises(ValueError):
            self.cart.dispatch("/add", self.request)
        self.product["price"] -= 1
        self.product["inventoryOptions"][0]["quantity"] = 0
        with self.assertRaises(ValueError):
            self.cart.dispatch("/add", self.request)
        self.assertTrue(all(len(c.args) == 1 for c in http.call_args_list))

    @patch("response_viewer.local_http")
    def test_hidden_product_cannot_be_added(self, http):
        self.product["productStatus"] = "HIDDEN"
        http.return_value = 200, dict(data=self.product)
        with self.assertRaises(ValueError):
            self.cart.dispatch("/options", self.request)

    @patch("response_viewer.local_http")
    def test_existing_different_option_is_not_reported_as_success(self, http):
        existing = [dict(productId=self.pid, inventoryId=str(uuid4()))]
        http.side_effect = [(200, dict(data=self.product)), (200, dict(data=dict(items=existing)))]
        with self.assertRaises(ValueError):
            self.cart.dispatch("/add", self.request)
