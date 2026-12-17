"""저장된 평가 계획을 반복할 때마다 임시 장바구니를 새로 만든다."""
from contextlib import contextmanager
from uuid import uuid4


def _check_product(item, product):
    product_id = item["productId"]
    if product["id"] != product_id:
        raise ValueError("product drift")
    current_name = product["productName"]
    if current_name != item.get("productName", current_name):
        raise ValueError("product drift")


def _select_inventory(options, quantity):
    # 여러 재고에 수량을 나누지 않고, 한 번에 담을 수 있는 첫 재고를 쓴다.
    for option in options:
        if option["quantity"] >= quantity:
            return option["inventoryId"]
    raise ValueError("inventory")


def prepare(http, base, buyer, items, expected):
    """담기에 성공한 수량을 expected에 누적하고 실제 장바구니가 일치할 때만 반환한다."""
    for item in items:
        product_id = item["productId"]
        quantity = item["quantity"]
        product = http(base + "/products/" + product_id)[1]["data"]
        _check_product(item, product)
        inventory_id = _select_inventory(product["inventoryOptions"], quantity)
        http(base + "/carts/items", "POST", buyer, {
            "productId": product_id,
            "quantity": quantity,
            "inventoryId": inventory_id,
            "unitPrice": product["price"],
        })
        expected[product_id] = expected.get(product_id, 0) + quantity

    actual = http(base + "/carts", owner=buyer)[1]["data"]["items"]
    # 상품 ID로 묶으면 같은 상품이 두 줄로 나뉜 경우를 놓칠 수 있다.
    if len(actual) != len(expected):
        raise ValueError("cart drift")
    quantities = {item["productId"]: item["quantity"] for item in actual}
    if quantities != expected:
        raise ValueError("cart drift")
    return actual


@contextmanager
def disposable(http, sql, base):
    """이미 장바구니가 있는 소유자는 건드리지 않고 평가용 장바구니만 정리한다."""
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
