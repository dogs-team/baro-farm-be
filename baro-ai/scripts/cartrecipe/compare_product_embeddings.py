"""같은 판매 상품 CSV에서 Small과 Large의 768차원 코사인 상위 3개를 비교한다."""
import argparse
from array import array
import csv
import hashlib
from heapq import nsmallest
import io
import json
import math
import os
from pathlib import Path

from embed_catalog import DIMS, MODEL, request_embeddings


def read_catalog(snapshot):
    rows = csv.DictReader(io.StringIO(snapshot.decode("utf-8-sig")))
    products = {}
    for row in rows:
        pid, name = row["상품ID"], row["판매상품명"]
        if not pid.strip() or not name.strip() or pid in products:
            raise ValueError("상품 ID와 판매명이 필요하며 ID는 고유해야 합니다.")
        products[pid] = name
    if len(products) < 4:
        raise ValueError("상위 세 상품을 비교하려면 기준 상품을 포함해 네 상품 이상이 필요합니다.")
    return products


def rank_model(products, queries, model, key):
    # 모델마다 같은 이름 목록으로 독립된 인메모리 색인을 만든다.
    names = sorted(set(products.values()))
    index = {}
    for start in range(0, len(names), 32):
        batch = names[start:start + 32]
        for name, vector in zip(batch, request_embeddings(batch, key, model), strict=True):
            norm = math.sqrt(sum(x * x for x in vector))
            if not norm:
                raise ValueError("길이가 0인 임베딩은 코사인 유사도를 계산할 수 없습니다.")
            index[name] = array("f", (x / norm for x in vector))

    rankings = {}
    for query in queries:
        query_vector = index[products[query]]
        scores = {name: sum(a * b for a, b in zip(query_vector, vec)) for name, vec in index.items()}
        top = nsmallest(3, (pid for pid in products if pid != query),
                        key=lambda pid: (-scores[products[pid]], pid))
        rankings[query] = [{"productId": pid, "name": products[pid], "cosine": scores[products[pid]]}
                           for pid in top]
    return rankings


def family_errors(rankings, labels):
    """모델에 제공하지 않은 평가용 대분류로 상위 세 자리의 오노출을 센다."""
    slots = wrong = affected = first = 0
    for query, candidates in rankings.items():
        mismatches = [labels[item["productId"]] != labels[query] for item in candidates]
        slots += len(candidates)
        wrong += sum(mismatches)
        affected += any(mismatches)
        first += mismatches[0]
    return {"queries": len(rankings), "slots": slots, "wrongFamilySlots": wrong,
            "queriesWithWrongFamily": affected, "wrongFamilyAtRank1": first}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("catalog", type=Path, help="같은 시점의 판매 가능 상품 CSV (상품ID, 판매상품명)")
    parser.add_argument("--query", action="append", required=True, help="기준 상품 ID. 여러 번 지정 가능")
    args = parser.parse_args()
    snapshot = args.catalog.read_bytes()
    products = read_catalog(snapshot)
    rows = csv.DictReader(io.StringIO(snapshot.decode("utf-8-sig")))
    labels = {r["상품ID"]: r["대분류"].strip() for r in rows} if "대분류" in rows.fieldnames else {}
    if labels and not all(labels.values()):
        parser.error("대분류 열을 사용할 때는 모든 상품을 판정해야 합니다.")
    if set(args.query) - products.keys():
        parser.error("모든 기준 상품이 CSV에 있어야 합니다.")
    result = {"catalogSha256": hashlib.sha256(snapshot).hexdigest(), "products": len(products),
              "dimensions": DIMS, "queries": {pid: products[pid] for pid in args.query}, "rankings": {}}
    key = os.environ["OPENAI_API_KEY"]
    for model in (MODEL, "text-embedding-3-large"):
        result["rankings"][model] = rank_model(products, result["queries"], model, key)
    if labels:
        result["familyErrors"] = {model: family_errors(rankings, labels)
                                  for model, rankings in result["rankings"].items()}
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
