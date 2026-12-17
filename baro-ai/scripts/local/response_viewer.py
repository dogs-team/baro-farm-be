"""Run the local response viewer from the repository root with Python 3."""
import csv
import signal
import json
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from uuid import UUID
from urllib.error import HTTPError, URLError

from shopping_cart import actual_shopping_cart, local_http

PORT = 18107
ORIGIN = f"http://127.0.0.1:{PORT}"
REPORT = Path(__file__).resolve().parents[2] / "docs/reports/recipe-response-viewer.html"
# 대표 상품은 새 도매 스냅샷에서 바뀔 수 있으므로 시연할 판매명만 고정한다.
CATALOG = Path(__file__).resolve().parents[2] / "data/recommendations/wholesale-products.csv"


SHOP = "http://127.0.0.1:18083/api/v1"
AI = "http://127.0.0.1:18098/api/v1/recommendations/recipes/"


def live_basket():
    names = ["감자1kg", "대란1판", "한우/국거리1+", "양파1kg"]
    with CATALOG.open(encoding="utf-8-sig", newline="") as data:
        products = {r["판매상품명"]: r["상품ID"] for r in csv.DictReader(data)
                    if r["판매상품명"] in names and int(r["판매가능수량"]) > 0}
    return [{"productId": products[name], "productName": name} for name in names]


class DemoCart:
    """한 로컬 실행에서 만든 임시 장바구니만 읽고 쓴다."""

    def __init__(self, owner):
        self.owner = owner
        self.offers = {}

    def items(self):
        return local_http(SHOP + "/carts", owner=self.owner)[1]["data"]["items"]

    def options(self, pid):
        if pid not in self.offers:
            raise ValueError("Expired offer")
        product = local_http(SHOP + "/products/" + str(UUID(pid)))[1]["data"]
        if (product["id"] != pid or product["price"] != self.offers[pid]
                or product.get("productStatus") not in {"ON_SALE", "DISCOUNTED"}):
            raise ValueError("Price changed")
        return [o for o in product["inventoryOptions"] if o.get("inventoryId") and o["quantity"] > 0]

    def dispatch(self, path, payload):
        if path == "/cart":
            return self.items()
        if path == "/recommend":
            query = payload.get("query") if isinstance(payload, dict) else None
            if not isinstance(query, str) or not query.strip() or set(payload) != {"query"}:
                raise ValueError("Expected a recipe query")
            self.offers.clear()
            wire = local_http(AI + str(self.owner), "POST", self.owner,
                              dict(query=query.strip()))[1]
            for group in wire["data"]["missingRecommendations"]:
                for p in group["products"]:
                    self.offers[p["productId"]] = p["price"]
            return wire["data"]
        pid = payload["productId"]
        options = self.options(pid)
        if path == "/options":
            return options
        inventory = payload["inventoryId"]
        if not any(o["inventoryId"] == inventory for o in options):
            raise ValueError("Invalid option")
        existing = [i for i in self.items() if i["productId"] == pid]
        if existing and not any(i["inventoryId"] == inventory for i in existing):
            raise ValueError("Cart changed")
        if not existing:
            local_http(SHOP + "/carts/items", "POST", self.owner,
                       dict(productId=pid, inventoryId=inventory, quantity=1, unitPrice=self.offers[pid]))
        updated = self.items()
        if not any(i["productId"] == pid and i["inventoryId"] == inventory for i in updated):
            raise ValueError("Cart change not confirmed")
        self.offers.clear()
        return updated


# 로컬 HTML 화면과 시연 요청을 처리하는 HTTP 핸들러.
class Viewer(BaseHTTPRequestHandler):
    # 응답 바이트 길이와 형식을 지정하고, 시연 결과가 캐시에 남지 않게 전송한다.
    def reply(self, status, body, mime):
        self.send_response(status)
        self.send_header("Content-Type", mime + "; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    # 로컬 루트 경로에 저장된 레시피 응답 뷰어 HTML을 제공한다.
    def do_GET(self):
        if self.headers.get("Host") != f"127.0.0.1:{PORT}" or self.path != "/":
            self.send_error(404)
            return
        self.reply(200, REPORT.read_bytes(), "text/html")

    def do_POST(self):
        if (self.path not in {"/cart", "/recommend", "/options", "/add"}
                or self.headers.get("Host") != f"127.0.0.1:{PORT}"
                or self.headers.get("Origin") != ORIGIN or self.headers.get_content_type() != "application/json"):
            self.send_error(403)
            return
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 < size <= 1024 * 1024:
                self.send_error(413)
                return
            data = self.server.cart.dispatch(self.path, json.loads(self.rfile.read(size)))
            self.reply(200, json.dumps(data, ensure_ascii=False).encode(), "application/json")
        except HTTPError as error:
            self.send_error(error.code)
        except (ValueError, KeyError, TypeError):
            self.send_error(400)
        except (URLError, OSError, RuntimeError):
            self.send_error(502)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, lambda *_: exit(0))
    with actual_shopping_cart(live_basket()) as buyer, HTTPServer(("127.0.0.1", PORT), Viewer) as server:
        server.cart = DemoCart(buyer)
        print(f"장바구니 실제 응답 보기  {ORIGIN}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
