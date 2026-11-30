"""Backfill the source catalog's real 768-dimensional vectors, resuming from local MySQL.

python3 embed_catalog.py PATH_TO_WHOLESALE_CSV --mysql-env PATH_TO_LOCAL_MYSQL_ENV
Only original public product names are sent to the configured Gemini embedding model.
Quotas stop the pass. Repeat the command to resume with persisted vectors.
"""
import argparse
from collections import defaultdict
import hashlib
import json
import math
import os
import re
import time
from pathlib import Path
import subprocess
import urllib.error
import urllib.request
from uuid import NAMESPACE_URL, uuid5

from import_source import CATALOG, MYSQL, local_es, rows_for, sql_text
from prepare_catalog import mysql

# application.yml의 상품 임베딩 모델과 기존 벡터 공간을 맞춘다.
MODEL = "gemini-embedding-001"
# product 인덱스와 상세·개인화 검색이 함께 사용하는 출력 차원이다.
DIMS = 768


def cache_sql(statement):
    return subprocess.run(MYSQL, input=statement, text=True, capture_output=True, check=True).stdout


def sha(name):
    return hashlib.sha256(name.encode()).hexdigest()


def cached(names):
    keys = ",".join(f"UNHEX('{sha(name)}')" for name in names)
    result = cache_sql(f"SELECT HEX(product_name),embedding FROM catalog_name_embeddings "
                       f"WHERE model_name='{MODEL}' AND dims={DIMS} AND name_sha IN ({keys});")
    return {bytes.fromhex(n).decode(): json.loads(v) for n, v in
            (line.split("\t", 1) for line in result.splitlines())}


def embed(names, key):
    uri = f"https://generativelanguage.googleapis.com/v1beta/models/{MODEL}:batchEmbedContents"
    data = {"requests": [{"model": "models/" + MODEL, "content": {"parts": [{"text": name}]},
                           "outputDimensionality": DIMS} for name in names]}
    request = urllib.request.Request(uri, json.dumps(data, ensure_ascii=False).encode(),
                                     headers={"Content-Type": "application/json", "x-goog-api-key": key})
    with urllib.request.urlopen(request, timeout=50) as response:
        values = [entry["values"] for entry in json.load(response)["embeddings"]]
    if len(values) != len(names) or any(len(v) != DIMS or not all(math.isfinite(x) for x in v) for v in values):
        raise ValueError("Unexpected embedding response shape")
    rows = [f"('{MODEL}',{DIMS},UNHEX('{sha(name)}'),{sql_text(name)},{sql_text(json.dumps(v))})"
            for name, v in zip(names, values)]
    cache_sql("INSERT INTO catalog_name_embeddings VALUES " + ",".join(rows)
              + " ON DUPLICATE KEY UPDATE name_sha=catalog_name_embeddings.name_sha;")
    return dict(zip(names, values))


def apply_updates(index, documents, vectors, digest):
    for start in range(0, len(documents), 250):
        lines = []
        for pid, name in documents[start:start + 250]:
            lines.append(json.dumps({"update": {"_id": pid, "retry_on_conflict": 3}}))
            lines.append(json.dumps({"script": {"source":
                "if (ctx._source.sourceHash == params.hash && ctx._source.productName == params.name "
                "&& ctx._source.vector == null) {ctx._source.vector = params.vec} else {ctx.op = 'noop'}",
                "params": {"hash": digest, "name": name, "vec": vectors[name]}}}, separators=(",", ":")))
        result = local_es("POST", "/" + index + "/_bulk", "\n".join(lines) + "\n", ndjson=True)
        if result["errors"]:
            raise RuntimeError("Bulk vector update failed. The source vectors are cached for the next run.")


def catalog_groups(csv_path, digest, env, index):
    # Join by the source-derived UUID. A new product with a similar name must never be updated.
    id_to_name = {pid: bytes.fromhex(title).decode() for pid, title in
                  (line.split("\t") for line in mysql("SELECT BIN_TO_UUID(id),HEX(product_name) FROM product "
                      "WHERE product_status IN (\'ON_SALE\',\'DISCOUNTED\')", env).splitlines())}
    groups = defaultdict(list)
    for n, row in enumerate(rows_for("wholesale", csv_path), 1):
        name = row["판매상품명"]
        origin = f"{CATALOG['wholesale'][0]}#{digest}/{n}"
        pid = str(uuid5(NAMESPACE_URL, origin))
        if id_to_name.get(pid) == name:
            groups[name].append(pid)
    # Stable traversal when a previous run hit the daily quota. Read only IDs, never fetch full vectors.
    after = None
    while True:
        body = {"size": 5000, "_source": False, "sort": [{"productId": "asc"}],
                "query": {"bool": {"filter": [{"term": {"sourceHash": digest}}, {"exists": {"field": "vector"}}]}}}
        if after:
            body["search_after"] = after
        hits = local_es("POST", "/" + index + "/_search", body)["hits"]["hits"]
        if not hits:
            break
        for hit in hits:
            id_to_name.pop(hit["_id"], None)
        after = hits[-1]["sort"]
    return {name: pending for name, ids in groups.items() if (pending := [pid for pid in ids if pid in id_to_name])}


def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("source", type=Path)
    args.add_argument("--mysql-env", type=Path, required=True)
    cfg = args.parse_args()
    digest = hashlib.sha256(cfg.source.read_bytes()).hexdigest()
    index = next(iter(local_es("GET", "/_alias/product")))
    if not index.startswith("product-wholesale-") or digest[:16] not in index:
        raise ValueError("Product alias does not match the expected source snapshot")
    secret = dict(line.split("=", 1) for line in cfg.mysql_env.read_text().splitlines() if "=" in line)
    env = dict(os.environ, MYSQL_PWD=secret["MYSQL_PASSWORD"])
    key = os.environ["BARO_AI_GEMINI_KEY"]
    cache_sql("CREATE TABLE IF NOT EXISTS catalog_name_embeddings (model_name VARCHAR(64) NOT NULL, "
              "dims INT NOT NULL,name_sha BINARY(32) NOT NULL,product_name TEXT NOT NULL,embedding JSON NOT NULL,"
              "PRIMARY KEY(model_name,dims,name_sha)) ENGINE=InnoDB;")
    # [1단계: 원본 행과 실제 쇼핑 상품을 대조] 다른 데이터셋의 동명 상품에 벡터를 쓰지 않는다.
    groups = catalog_groups(cfg.source, digest, env, index)
    # 한도가 소진된 날에도 이미 만들어 둔 벡터는 새 판매 등록에 적용한다.
    known = cache_sql(f"SELECT HEX(product_name) FROM catalog_name_embeddings WHERE model_name='{MODEL}' "
                      f"AND dims={DIMS};")
    known_names = {bytes.fromhex(line).decode() for line in known.splitlines()}
    names = sorted(groups, key=lambda n: (n not in known_names, -len(groups[n]), n))
    total = sum(map(len, groups.values()))
    print(f"pending: {len(names)} original titles for {total} product documents", flush=True)
    processed = 0
    for start in range(0, len(names), 32):
        batch = names[start:start + 32]
        # [2단계: 이름별 임베딩을 재사용] 같은 이름으로 등록된 여러 상품은 모델을 한 번만 부른다.
        vectors = cached(batch)
        missing = [n for n in batch if n not in vectors]
        while missing:
            try:
                vectors.update(embed(missing, key))
                break
            except urllib.error.HTTPError as exc:
                err = json.load(exc).get("error", {})
                details = err.get("details", [])
                quotas = [v.get("quotaId", v.get("quotaMetric", "unspecified")) for d in details
                          for v in d.get("violations", [])]
                retry_after = next((d["retryDelay"] for d in details if "retryDelay" in d), "")
                if exc.code == 429 and quotas and all("PerMinute" in q for q in quotas):
                    # 제공자가 명시한 분당 한도만 기다린다. 일일 할당량·권한 오류는 수동 재개 대상이다.
                    seconds = float(retry_after[:-1]) if re.fullmatch(r"\d+(?:\.\d+)?s", retry_after) else 60
                    print(f"Minute quota; vendor retry after {seconds:g}s", flush=True)
                    time.sleep(max(seconds + 1, 2))
                    continue
                print(f"Gemini HTTP {exc.code}: {err.get('status')}; quota={quotas}, retry={retry_after}, "
                      f"completed documents {processed}/{total}", flush=True)
                raise SystemExit(2) from None
        docs = [(pid, n) for n in batch for pid in groups[n]]
        # [3단계: 해당 원본의 개별 문서에 반영] 이미 받은 벡터는 실패 뒤에도 로컬 DB에서 재사용한다.
        apply_updates(index, docs, vectors, digest)
        processed += len(docs)
        if start % 320 == 0 or processed == total:
            print(f"completed {processed}/{total} documents", flush=True)
    local_es("POST", "/" + index + "/_refresh")


if __name__ == "__main__":
    main()
