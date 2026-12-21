"""응답 뷰어와 장바구니 평가가 공유하는 로컬 쇼핑 API 호출과 임시 장바구니 관리."""
import json
import subprocess
from contextlib import contextmanager
from urllib.request import Request, urlopen
from uuid import uuid4


# 로컬 서비스에 JSON 요청을 보내고 HTTP 상태와 본문을 돌려준다. owner가 있으면 사용자 헤더를 넣는다.
def local_http(url, method="GET", owner=None, payload=None, *, trace_id=None):
    headers = {"Content-Type": "application/json"}
    if trace_id:
        headers["X-Evaluation-Id"] = trace_id
    if owner:
        headers["X-User-Id"] = str(owner)
    request = Request(url, method=method, headers=headers,
                      data=None if payload is None else json.dumps(payload).encode())
    with urlopen(request, timeout=60) as response:
        return response.status, json.load(response)


# 평가용 장바구니 준비와 정리에 필요한 SQL을 로컬 쇼핑 DB에 실행한다.
def shopping_sql(unquoted_sql):
    # 비밀번호는 로컬 컨테이너 안에서만 참조한다. 인자·결과·추적 파일에는 넣지 않는다.
    return subprocess.run(
        ["docker", "exec", "-i", "baro-shopping-recipe-mysql", "sh", "-c",
         'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysql --user="$MYSQL_USER" -BN baro_shopping'],
        input=unquoted_sql, text=True, capture_output=True, check=True).stdout.strip()


@contextmanager
def actual_shopping_cart(products):
    """Create a disposable shopping basket using only verified real source items."""
    buyer = uuid4()
    base = "http://127.0.0.1:18083/api/v1"
    owner_key = f"buyer_id=X'{buyer.hex}'"
    if shopping_sql(f"SELECT COUNT(*) FROM cart WHERE {owner_key}") != "0":
        raise ValueError("Temporary cart owner already exists")
    try:
        for product in products:
            _, response = local_http(base + "/products/" + product["productId"])
            detail = response["data"]
            option = next(o for o in detail["inventoryOptions"] if o["quantity"] > 0)
            if detail["productName"] != product["productName"]:
                raise ValueError("Frozen title no longer matches the real catalog")
            local_http(base + "/carts/items", "POST", buyer, {
                "productId": detail["id"], "quantity": 1, "unitPrice": detail["price"],
                "inventoryId": option["inventoryId"]})
        _, response = local_http(base + "/carts", owner=buyer)
        actual = {p["productId"]: p["productName"] for p in response["data"]["items"]}
        if actual != {p["productId"]: p["productName"] for p in products}:
            raise ValueError("Live shopping cart diverged from the frozen evaluation input")
        yield buyer
    finally:
        # 삭제 범위는 이번 실행 직전 비어 있음을 확인한 UUID 하나다. 앱은 항목만 지워 빈 cart 행도 정리한다.
        if shopping_sql(f"SELECT COUNT(*) FROM cart WHERE {owner_key}") != "0":
            local_http(base + "/carts", "DELETE", buyer)
            shopping_sql(f"DELETE FROM cart WHERE {owner_key} AND NOT EXISTS "
                         "(SELECT 1 FROM cart_item WHERE cart_item.cart_id=cart.id)")
            if shopping_sql(f"SELECT COUNT(*) FROM cart WHERE {owner_key}") != "0":
                raise ValueError("Temporary evaluation cart cleanup failed")
