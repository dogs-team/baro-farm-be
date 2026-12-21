"""Replay immutable plans with one disposable shopping cart per repetition."""
from contextlib import contextmanager
from uuid import uuid4


def prepare(http, base, buyer, items, expected):
    for p in items:
        pid, qty = p["productId"], p["quantity"]
        product = http(base + "/products/" + pid)[1]["data"]
        if product["id"] != pid or product["productName"] != p.get("productName", product["productName"]):
            raise ValueError("product drift")
        option = next((i for i in product["inventoryOptions"] if i["quantity"] >= qty), None)
        if not option:
            raise ValueError("inventory")
        http(base + "/carts/items", "POST", buyer, dict(productId=pid, quantity=qty,
             inventoryId=option["inventoryId"], unitPrice=product["price"]))
        expected[pid] = expected.get(pid, 0) + qty
    actual = http(base + "/carts", owner=buyer)[1]["data"]["items"]
    if len(actual) != len(expected) or {p["productId"]: p["quantity"] for p in actual} != expected:
        raise ValueError("cart drift")
    return actual


@contextmanager
def disposable(http, sql, base):
    buyer = uuid4()
    where = f"buyer_id=X'{buyer.hex}'"
    count = f"SELECT COUNT(*) FROM cart WHERE {where}"
    if sql(count) != "0":
        raise ValueError("owner collision")
    try:
        yield buyer
    finally:
        if sql(count) != "0":
            http(base + "/carts", "DELETE", buyer)
            sql(f"DELETE FROM cart WHERE {where} AND NOT EXISTS "
                "(SELECT 1 FROM cart_item WHERE cart_item.cart_id=cart.id)")
            if sql(count) != "0":
                raise ValueError("temporary cart cleanup failed")
