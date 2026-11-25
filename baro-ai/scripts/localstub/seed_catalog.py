"""Export verified wholesale products for the local cart stub and vector benchmark."""
import argparse
import json
from pathlib import Path
from urllib.request import Request, urlopen


# 원본 해시·행 번호가 있는 판매 가능 상품을 조회해 스텁과 벤치마크가 읽는 목록으로 변환한다.
def export_catalog(es_url, limit):
    query = {
        "size": limit,
        "_source": ["productId", "productName", "productCategoryCode", "productCategoryName",
                    "listedItem", "sourceHash", "sourceRow"],
        "query": {"bool": {"filter": [
            {"exists": {"field": "sourceHash"}},
            {"exists": {"field": "sourceRow"}},
            {"terms": {"status": ["ON_SALE", "DISCOUNTED"]}},
        ]}},
        "sort": [{"sourceRow": "asc"}, {"productId": "asc"}],
    }
    request = Request(es_url.rstrip("/") + "/product/_search",
                      data=json.dumps(query).encode(), headers={"Content-Type": "application/json"})
    with urlopen(request, timeout=15) as response:
        hits = json.load(response)["hits"]["hits"]
    rows = []
    for hit in hits:
        product = hit["_source"]
        rows.append({
            "productId": product["productId"], "productName": product["productName"],
            "categoryCode": product["productCategoryCode"], "categoryName": product["productCategoryName"],
            "listedItem": product.get("listedItem"), "sourceHash": product["sourceHash"],
            "sourceRow": product["sourceRow"],
        })
    return rows


# 상품 색인에서 표본을 읽어 지정한 경로에 JSON 파일로 저장한다.
def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--es", default="http://127.0.0.1:19200")
    parser.add_argument("--limit", type=int, default=70)
    parser.add_argument("--out", type=Path, default=Path(__file__).with_name("seeded-products.json"))
    args = parser.parse_args()
    if not 1 <= args.limit <= 10000:
        parser.error("--limit must be between 1 and 10000")
    rows = export_catalog(args.es, args.limit)
    if not rows:
        parser.exit(1, "No saleable products with wholesale source rows were found. Load the real catalog first.\n")
    args.out.write_text(json.dumps(rows, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"{len(rows)} source-backed products exported to {args.out}")


if __name__ == "__main__":
    main()
