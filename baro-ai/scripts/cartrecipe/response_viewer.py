"""Run the local response viewer from the repository root with Python 3."""
import csv
import json
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.error import HTTPError, URLError

from evaluate_baskets import actual_shopping_cart, local_http

PORT = 18107
ORIGIN = f"http://127.0.0.1:{PORT}"
REPORT = Path(__file__).resolve().parents[2] / "docs/reports/recipe-response-viewer.html"
# 대표 상품은 새 도매 스냅샷에서 바뀔 수 있으므로 시연할 판매명만 고정한다.
CATALOG = Path(__file__).resolve().parents[2] / "data/recommendations/wholesale-products.csv"


def live_basket():
    """현재 도매 카탈로그의 고사리 대표 상품을 쇼핑 장바구니 검증에 넘긴다."""
    with CATALOG.open(encoding="utf-8-sig", newline="") as data:
        for row in csv.DictReader(data):
            if row["판매상품명"] == "고사리/건고사리":
                return [{"productId": row["상품ID"], "productName": row["판매상품명"]}]
    raise ValueError("고사리/건고사리 대표 상품을 찾을 수 없습니다.")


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

    # 고사리 상품으로 임시 장바구니를 만들어 첫 추천 또는 후속 질문 API의 실제 응답을 화면에 전달한다.
    def do_POST(self):
        if (self.path != "/demo" or self.headers.get("Host") != f"127.0.0.1:{PORT}"
                or self.headers.get("Origin") != ORIGIN or self.headers.get_content_type() != "application/json"):
            self.send_error(403)
            return
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 < size <= 1024 * 1024:
                self.send_error(413)
                return
            payload = json.loads(self.rfile.read(size))
            messages = payload["messages"]
            previous = payload.get("currentRecipeId")
            if not isinstance(messages, list) or not all(isinstance(m, str) and m.strip() for m in messages):
                raise ValueError()
            if previous is not None and not isinstance(previous, str):
                raise ValueError()
        except (ValueError, KeyError, TypeError):
            self.send_error(400)
            return
        try:
            with actual_shopping_cart(live_basket()) as owner:
                url = f"http://127.0.0.1:18098/api/v1/recommendations/recipes/{owner}"
                if messages:
                    status, data = local_http(url + "/chat", "POST", owner,
                                              {"messages": messages, "currentRecipeId": previous})
                else:
                    status, data = local_http(url, owner=owner)
            self.reply(status, json.dumps(data, ensure_ascii=False).encode(), "application/json")
        except (HTTPError, URLError, TimeoutError, RuntimeError, ValueError, StopIteration, OSError) as error:
            self.log_error("local demo request failed (%s)", type(error).__name__)
            self.send_error(502, "Check local shopping and recipe services")
        except Exception as error:
            self.log_error("local basket setup or cleanup failed (%s)", type(error).__name__)
            self.send_error(502, "Check local shopping database and Docker")


if __name__ == "__main__":
    print(f"장바구니 실제 응답 보기  {ORIGIN}", flush=True)
    with HTTPServer(("127.0.0.1", PORT), Viewer) as server:
        server.serve_forever()
