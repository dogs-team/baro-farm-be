"""Build the product-detail recommendation catalog from an imported wholesale snapshot.

Usage: python3 prepare_similar_catalog.py ORIGINAL_CSV OUTPUT_CSV
The local ES alias exposes the same product documents without copying their embeddings.
"""
import argparse
import csv
import hashlib
import os
from collections import Counter
from pathlib import Path
from tempfile import NamedTemporaryFile

from import_source import existing_es, local_es, catalog_source_rows

ALIAS = "similar-product-catalog"
FIELDS = ("원본행", "상품ID", "판매상품명", "품목", "품종", "판매단가", "포장단위", "포장규격", "판매가능수량", "상품등록일자")


# 같은 원본 파일에서 색인한 상품들을 원본 행 번호로 모은다. 같은 행이 두 번 나오면 중단한다.
def indexed_products(index, digest):
    docs = {}
    query = {"size": 4000, "_source": ["sourceRow", "productName", "price", "status"],
             "query": {"term": {"sourceHash": digest}}, "sort": [{"sourceRow": "asc"}, {"productId": "asc"}]}
    while True:
        hits = local_es("POST", f"/{index}/_search", query)["hits"]["hits"]
        if not hits:
            return docs
        for hit in hits:
            doc = hit["_source"]
            number = doc["sourceRow"]
            if number in docs:
                raise ValueError(f"Duplicate indexed source row {number}")
            docs[number] = (hit["_id"], doc)
        query["search_after"] = hits[-1]["sort"]


# 판매명마다 구매 가능한 최신 등록 행 하나를 고르고, 대표 상품과 집계 건수를 반환한다.
def representatives(path, docs):
    chosen = {}
    counts = Counter()
    for number, row in catalog_source_rows("wholesale", path):
        counts["raw"] += 1
        entry = docs.pop(number, None)
        if entry is None:
            counts["not_in_catalog"] += 1
            continue
        pid, doc = entry
        name = row["판매상품명"]
        if name != doc["productName"]:
            raise ValueError(f"Product name mismatch at {number}")
        if doc["status"] not in ("ON_SALE", "DISCOUNTED") or int(row["판매가능수량"]) <= 0:
            counts["unavailable"] += 1
            continue
        counts["saleable"] += 1
        if name in chosen and chosen[name]["상품등록일자"] >= row["상품등록일자"]:
            continue
        # ISO dates sort chronologically. Equal dates retain the earliest source row.
        chosen[name] = {field: row[field] for field in FIELDS[2:]}
        chosen[name].update(원본행=number, 상품ID=pid)
    if docs or not chosen:
        raise ValueError("Source and indexed snapshot do not match")
    return chosen, counts


# 대표 상품 CSV와 같은 행만 보이도록 로컬 추천용 Elasticsearch 별칭의 필터를 맞춘다.
def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("source", type=Path)
    args.add_argument("output", type=Path)
    cfg = args.parse_args()
    if cfg.source.resolve() == cfg.output.resolve():
        raise ValueError("The source and output paths must differ")
    digest = hashlib.sha256(cfg.source.read_bytes()).hexdigest()
    index = "product"
    if set(existing_es("/product")) != {index}:
        raise ValueError("The source does not match the current product catalog")
    chosen, counts = representatives(cfg.source, indexed_products(index, digest))
    row_numbers = [row["원본행"] for row in chosen.values()]
    filters = [{"term": {"sourceHash": digest}}, {"terms": {"sourceRow": row_numbers}},
               {"terms": {"status": ["ON_SALE", "DISCOUNTED"]}}]
    selection = {"bool": {"filter": filters}}
    if local_es("POST", f"/{index}/_count", {"query": selection})["count"] != len(chosen):
        raise ValueError("Selected ES count differs from the export")
    cfg.output.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(mode="w", dir=cfg.output.parent, encoding="utf-8-sig",
                            newline="", delete=False) as temp:
        temp_path = Path(temp.name)
        try:
            writer = csv.DictWriter(temp, fieldnames=FIELDS)
            writer.writeheader()
            writer.writerows(chosen.values())
            temp.flush()
            old = existing_es("/_alias/" + ALIAS)
            actions = [{"remove": {"index": i, "alias": ALIAS}} for i in old if i != index]
            actions.append({"add": {"index": index, "alias": ALIAS, "filter": selection, "is_write_index": False}})
            local_es("POST", "/_aliases", {"actions": actions})
            os.replace(temp_path, cfg.output)
        finally:
            temp_path.unlink(missing_ok=True)
    print(dict(counts), "representatives", len(chosen), "source SHA-256", digest)


if __name__ == "__main__":
    main()
